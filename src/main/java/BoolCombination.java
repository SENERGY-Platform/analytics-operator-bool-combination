/*
 * Copyright 2021 InfAI (CC SES)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import org.apache.kafka.common.protocol.types.Field;
import org.infai.ses.senergy.operators.BaseOperator;
import org.infai.ses.senergy.operators.Helper;
import org.infai.ses.senergy.operators.Message;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class BoolCombination extends BaseOperator {

    private final Map<String, String> results = new HashMap<>();
    private final Map<String, Boolean> tiltStates = new HashMap<>();
    private final Map<String, Boolean> windowStates = new HashMap<>();
    // time of the input the held state of a device came from; absent if unknown
    private final Map<String, Instant> windowTimes = new HashMap<>();
    private final Map<String, Instant> tiltTimes = new HashMap<>();

    final String windowOpen = "Door/Window Open";
    final String windowClosed = "Door/Window Closed";
    final int deviceIdLength = 57;

    final boolean debug = Boolean.parseBoolean(Helper.getEnv("DEBUG", "false"));

    @Override
    public Message configMessage(Message message) {
        message.addFlexInput("windowStatus");
        message.addFlexInput("tiltStatus");
        return message;
    }

    @Override
    public void run(Message message) {
        //message.output("status", null); // If not overwritten, old values might be used
        //message.output("device", null);
        Set<Map.Entry<String, Object>> windowEntries = message.getFlexInput("windowStatus").getFilterIdValueMap(Object.class).entrySet();
        Set<Map.Entry<String, Object>> tiltEntries = message.getFlexInput("tiltStatus").getFilterIdValueMap(Object.class).entrySet();

        String[] devices = new String[windowEntries.size() + tiltEntries.size()];
        int i = 0;
        String currentWindow = deviceOfCurrent(message.getFlexInput("windowStatus").getCurrentFilterId());
        String currentTilt = deviceOfCurrent(message.getFlexInput("tiltStatus").getCurrentFilterId());
        Instant time = parseTime(message.getInputTime().orElse(null));
        for (Map.Entry<String, Object> entr : windowEntries) {
            String device = getDeviceIdPartOfFilter(entr.getKey());
            devices[i] = device;
            i++;
            if (Objects.equals(device, currentWindow)) {
                setTime(windowTimes, device, time);
            }
            windowStates.put(device, toWindowState(entr.getValue()));
        }
        for (Map.Entry<String, Object> entr : tiltEntries) {
            String device = getDeviceIdPartOfFilter(entr.getKey());
            devices[i] = device;
            i++;
            if (Objects.equals(device, currentTilt)) {
                setTime(tiltTimes, device, time);
            }
            tiltStates.put(device, toTiltState(entr.getValue()));
        }

        if (debug) {
            System.out.println("Got messages from devices");
            for (String d : devices)
                System.out.println(d);
        }

        for (String device : devices) {
            String status;
            Boolean windowStatus = windowStates.get(device);
            Boolean tiltStatus = tiltStates.get(device);
            if (windowStatus == null) {
                if (debug)
                    System.out.println("Device has no windowState yet: " + device);
                continue;
            }
            if (tiltStatus == null) {
                if (debug)
                    System.out.println("Device has no tiltState yet: " + device);
                continue;
            }
            try {
                status = calculateStatus(windowStatus, tiltStatus);
            } catch (InvalidStatusException e) {
                System.err.println("Invalid state encountered, message ignored. Device: " + device);
                continue;
            }
            if (!results.containsKey(device) || !results.get(device).equals(status)) {
                results.put(device, status);
                message.output("status", status);
                message.output("device", device);
                if (debug)
                    System.out.println("Status: " + status + ", Device: " + device);
                return;
            }
        }
    }

    /**
     * A correction replaces the held window or tilt state of its device only if it corrects the point that
     * state was taken from; a deletion of that point removes the state until the device reports again. The
     * last status sent is not touched and nothing is sent: the next run of the device derives its status
     * from the corrected state. Corrections of earlier points or of points of unknown time are ignored.
     */
    @Override
    public void correct(Message message) {
        Instant time = parseTime(message.getInputTime().orElse(null));
        correctState(message, "windowStatus", windowStates, windowTimes, time, true);
        correctState(message, "tiltStatus", tiltStates, tiltTimes, time, false);
    }

    private void correctState(Message message, String input, Map<String, Boolean> states, Map<String, Instant> times,
                              Instant time, boolean window) {
        String device = deviceOfCurrent(message.getFlexInput(input).getCurrentFilterId());
        if (device == null) {
            return; // the corrected message does not feed this input
        }
        String info = " of " + input + " of device " + device + " at " + message.getInputTime().orElse("unknown time");
        if (time == null || !time.equals(times.get(device))) {
            System.out.println("Ignoring correction" + info + ": not the point of the held state");
            return;
        }
        if (message.isDeletion()) {
            states.remove(device);
            times.remove(device);
            System.out.println("Removed held state after deletion" + info);
            return;
        }
        try {
            Object value = message.getFlexInput(input).getValue(Object.class);
            states.put(device, window ? toWindowState(value) : toTiltState(value));
            System.out.println("Replaced held state by correction" + info);
        } catch (org.infai.ses.senergy.exceptions.NoValueException e) {
            System.out.println("Ignoring correction" + info + ": no value");
        }
    }

    private Boolean toWindowState(Object value) {
        Boolean b = false;
        if (value instanceof String){
            b = value.equals(windowClosed);
        }
        else if (value instanceof Boolean){
            b = (Boolean) value;
        }
        else if (value instanceof Integer){
            b = value.equals(23);
        }
        return b;
    }

    private Boolean toTiltState(Object value) {
        Boolean b = false;
        if (value instanceof String){
            b = value.equals("true");
        }
        else if (value instanceof Boolean){
            b = (Boolean) value;
        }
        return b;
    }

    private String deviceOfCurrent(String filterId) {
        return filterId == null ? null : getDeviceIdPartOfFilter(filterId);
    }

    private static void setTime(Map<String, Instant> times, String device, Instant time) {
        if (time != null) {
            times.put(device, time);
        } else {
            times.remove(device);
        }
    }

    private static Instant parseTime(String time) {
        if (time == null) {
            return null;
        }
        try {
            return Instant.parse(time);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private String calculateStatus(boolean windowStatus, boolean tiltStatus) throws InvalidStatusException {
        if (!windowStatus && tiltStatus) {
            return "tilted";
        } else if (!windowStatus && !tiltStatus) {
            return "opened";
        } else if (windowStatus && tiltStatus) {
            throw new InvalidStatusException();
        } else if (windowStatus && !tiltStatus) {
            return "closed";
        }
        throw new InvalidStatusException();
    }

    private String getDeviceIdPartOfFilter(String filter) {
        return filter.substring(0, Math.min(deviceIdLength, filter.length()));
    }
}
