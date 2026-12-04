/*
 * Copyright 2026 InfAI (CC SES)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import org.infai.ses.senergy.models.DeviceMessageModel;
import org.infai.ses.senergy.models.InputMessageModel;
import org.infai.ses.senergy.models.MessageModel;
import org.infai.ses.senergy.operators.Config;
import org.infai.ses.senergy.operators.Helper;
import org.infai.ses.senergy.operators.Message;
import org.infai.ses.senergy.operators.OperatorInterface;
import org.infai.ses.senergy.testing.utils.JSONHelper;
import org.infai.ses.senergy.utils.ConfigProvider;
import org.json.simple.JSONArray;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class CorrectionTest {

    private static Message prepared(OperatorInterface operator, String topicName, String json) {
        Message message = new Message();
        operator.configMessage(message);
        MessageModel model = new MessageModel();
        DeviceMessageModel deviceMessageModel = JSONHelper.getObjectFromJSONString(json, DeviceMessageModel.class);
        assert deviceMessageModel != null;
        model.putMessage(topicName, Helper.deviceToInputMessageModel(deviceMessageModel, topicName));
        return message.setMessage(model);
    }

    private final BoolCombination op = new BoolCombination();
    private String topic;

    @Before
    public void setUp() throws Exception {
        Config config = new Config(new JSONHelper().parseFile("config.json").toString());
        topic = config.getInputTopicsConfigs().get(0).getName();
        ConfigProvider.setConfig(config);
    }

    private static String point(String device, boolean tilt, boolean closed, boolean correction) {
        return "{\"device_id\":\"" + device + "\",\"value\":{\"reading\":{\"value\":\"" + tilt + "\",\"value2\":\"" +
                (closed ? "Door/Window Closed" : "Door/Window Open") + "\"}}" + (correction ? ",\"correction\":{\"source\":\"s\"}" : "") + "}";
    }

    private static String deletion(String device) {
        return "{\"device_id\":\"" + device + "\",\"value\":null,\"correction\":{\"source\":\"s\"}}";
    }

    private InputMessageModel input(String json, String topicName, String time) {
        DeviceMessageModel device = JSONHelper.getObjectFromJSONString(json, DeviceMessageModel.class);
        InputMessageModel input = Helper.deviceToInputMessageModel(device, topicName);
        input.setInputTime(time);
        if (device.getCorrection() != null) {
            input.setCorrectionTime(time);
        }
        return input;
    }

    private Message single(String json, String time) {
        Message m = new Message();
        op.configMessage(m);
        MessageModel model = new MessageModel();
        model.putMessage(topic, input(json, topic, time));
        return m.setMessage(model);
    }

    private String run(String json, String time) {
        Message m = single(json, time);
        op.run(m);
        return (String) m.getMessage().getOutputMessage().getAnalytics().get("status");
    }

    private void correct(String json, String time) {
        Message m = single(json, time);
        Assert.assertTrue(m.isCorrection());
        op.correct(m);
        Assert.assertNull(m.getMessage().getOutputMessage().getCorrection());
        Assert.assertTrue(m.getMessage().getOutputMessage().getAnalytics().isEmpty());
    }

    private static final String SPLIT_TOPICS = "{\"inputTopics\":[" +
            "{\"Name\":\"w\",\"FilterType\":\"DeviceId\",\"FilterValue\":\"1\",\"Mappings\":[{\"Dest\":\"windowStatus\",\"Source\":\"value.reading.value2\"}]}," +
            "{\"Name\":\"t\",\"FilterType\":\"DeviceId\",\"FilterValue\":\"1\",\"Mappings\":[{\"Dest\":\"tiltStatus\",\"Source\":\"value.reading.value\"}]}]}";

    private String runOn(String topicName, String json, String time) {
        Message m = new Message();
        op.configMessage(m);
        MessageModel model = new MessageModel();
        model.putMessage(topicName, input(json, topicName, time));
        m.setMessage(model);
        if (m.isCorrection()) {
            op.correct(m);
            Assert.assertNull(m.getMessage().getOutputMessage().getCorrection());
            Assert.assertTrue(m.getMessage().getOutputMessage().getAnalytics().isEmpty());
            return null;
        }
        op.run(m);
        return (String) m.getMessage().getOutputMessage().getAnalytics().get("status");
    }

    @Test
    public void correctionOfLastPointReplacesHeldState() {
        ConfigProvider.setConfig(new Config(SPLIT_TOPICS));
        Assert.assertNull(runOn("w", point("1", false, true, false), "2020-01-01T00:01:00Z"));
        // window closed and tilted is invalid: nothing is sent
        Assert.assertNull(runOn("t", point("1", true, false, false), "2020-01-01T00:02:00Z"));
        runOn("t", point("1", false, false, true), "2020-01-01T00:02:00Z");
        // the corrected tilt state is held: closed and not tilted
        Assert.assertEquals("closed", runOn("w", point("1", false, true, false), "2020-01-01T00:03:00Z"));
    }

    @Test
    public void correctionOfEarlierPointDoesNotReplaceHeldStateInSplitTopics() {
        ConfigProvider.setConfig(new Config(SPLIT_TOPICS));
        runOn("t", point("1", true, false, false), "2020-01-01T00:02:00Z");
        runOn("t", point("1", false, false, true), "2020-01-01T00:01:00Z");
        // tilted stays held: window open and tilted
        Assert.assertEquals("tilted", runOn("w", point("1", false, false, false), "2020-01-01T00:03:00Z"));
    }

    @Test
    public void deletionOfLastTiltPointRemovesTheTiltState() {
        ConfigProvider.setConfig(new Config(SPLIT_TOPICS));
        runOn("t", point("1", true, false, false), "2020-01-01T00:02:00Z");
        runOn("t", deletion("1"), "2020-01-01T00:02:00Z");
        Assert.assertNull(runOn("w", point("1", false, false, false), "2020-01-01T00:03:00Z"));
    }

    @Test
    public void correctionOfEarlierPointIsIgnored() {
        run(point("2", false, true, false), "2020-01-01T00:10:00Z");
        correct(point("2", true, false, true), "2020-01-01T00:05:00Z");
        // the held state is still closed: the same point again changes nothing
        Assert.assertNull(run(point("2", false, true, false), "2020-01-01T00:11:00Z"));
    }

    @Test
    public void correctionWithoutKnownTimeIsIgnored() {
        run(point("2", false, true, false), null);
        correct(point("2", true, false, true), "2020-01-01T00:05:00Z");
        Assert.assertNull(run(point("2", false, true, false), null));
    }

    @Test
    public void deletionOfLastPointRemovesTheState() {
        Assert.assertEquals("closed", run(point("2", false, true, false), "2020-01-01T00:10:00Z"));
        correct(deletion("2"), "2020-01-01T00:10:00Z");
        // the deletion left no state: the status is only derived again from the next point
        Assert.assertEquals("opened", run(point("2", false, false, false), "2020-01-01T00:11:00Z"));
    }

    @Test
    public void deletionOfEarlierPointIsIgnored() {
        run(point("2", false, true, false), "2020-01-01T00:10:00Z");
        correct(deletion("2"), "2020-01-01T00:05:00Z");
        Assert.assertNull(run(point("2", false, true, false), "2020-01-01T00:11:00Z"));
    }

    /**
     * A correction sends nothing and leaves the state alone: the run after it gives what an operator that never
     * saw the correction gives.
     */
    @Test
    public void correctionIsIgnoredAndLeavesStateUntouched() throws Exception {
        Config config = new Config(new JSONHelper().parseFile("config.json").toString());
        JSONArray messages = new JSONHelper().parseFile("messages.json");
        String topicName = config.getInputTopicsConfigs().get(0).getName();
        ConfigProvider.setConfig(config);
        OperatorInterface plain = new BoolCombination();
        OperatorInterface corrected = new BoolCombination();
        for (int i = 0; i < messages.size(); i++) {
            if (i == 2) {
                Message correction = prepared(corrected, topicName, "{\"device_id\":\"2\",\"value\":{\"reading\":{\"value\":\"false\",\"value2\":\"Door/Window Closed\"}},\"correction\":{\"previous\":{\"reading\":{\"value\":\"true\",\"value2\":\"Door/Window Open\"}},\"source\":\"meter-extractor/jobs/1\"}}");
                Assert.assertTrue(correction.isCorrection());
                corrected.correct(correction);
                Assert.assertNull(correction.getMessage().getOutputMessage().getCorrection());
                Assert.assertTrue(correction.getMessage().getOutputMessage().getAnalytics().isEmpty());
            }
            Message a = prepared(plain, topicName, messages.get(i).toString());
            Message b = prepared(corrected, topicName, messages.get(i).toString());
            plain.run(a);
            corrected.run(b);
            Assert.assertEquals("message " + i, a.getMessage().getOutputMessage().getAnalytics(), b.getMessage().getOutputMessage().getAnalytics());
        }
    }
}
