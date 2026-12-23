package io.ably.pubsub.types;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

public class MessagePatchSupportTest {

    private static Message decode(String json) throws MessageDecodeException {
        return Message.fromEncoded(JsonParser.parseString(json).getAsJsonObject(), null);
    }

    private static Message patchOf(String patches) throws MessageDecodeException {
        return decode("{ \"serial\": \"s1\", \"action\": 6, \"version\": { \"serial\": \"v2\" }, \"patches\": " +
            patches + " }");
    }

    private static Message toSend(MessagePatchHeaderOperation... headers) {
        Message message = new Message();
        message.serial = "s1";
        message.patches = new MessagePatches(new MessagePatchDataOperation[0], new MessagePatchExtras(headers));
        return message;
    }

    private static ErrorInfo checkFails(Message message) {
        return assertThrows(AblyException.class, () -> MessagePatchSupport.checkPatchMessage(message, null)).errorInfo;
    }

    @Test
    public void applyPatch_header_operation_without_key_fails_with_40038() throws Exception {
        Message message = decode("{ \"serial\": \"s1\", \"data\": \"x\" }");
        for (String op : new String[] { "set", "remove" }) {
            Message patch = patchOf("{ \"extras\": { \"headers\": [{ \"op\": \"" + op + "\", \"value\": \"v\" }] } }");

            ErrorInfo error = assertThrows(AblyException.class, () -> Message.applyPatch(message, patch)).errorInfo;

            assertEquals(40038, error.code);
            assertEquals(400, error.statusCode);
        }
    }

    @Test
    public void applyPatch_set_without_data_fails_with_40038() throws Exception {
        Message message = decode("{ \"serial\": \"s1\", \"data\": \"{\\\"a\\\":1}\", \"encoding\": \"json\" }");
        for (String op : new String[] {
            "{ \"op\": \"set\", \"path\": \"/a\" }",
            "{ \"op\": \"set\", \"path\": \"/a\", \"data\": null }",
            "{ \"op\": \"set\" }",
        }) {
            Message patch = patchOf("{ \"data\": [" + op + "] }");

            ErrorInfo error = assertThrows(op, AblyException.class, () -> Message.applyPatch(message, patch)).errorInfo;

            assertEquals(op, 40038, error.code);
            assertEquals(op, 400, error.statusCode);
        }
    }

    @Test
    public void applyPatch_set_of_json_null_sets_null() throws Exception {
        Message message = decode("{ \"serial\": \"s1\", \"data\": \"{\\\"a\\\":1}\", \"encoding\": \"json\" }");
        Message patch = patchOf("{ \"data\": [{ \"op\": \"set\", \"path\": \"/a\", \"data\": \"null\", \"encoding\": \"json\" }] }");

        assertEquals(JsonParser.parseString("{ \"a\": null }"), Message.applyPatch(message, patch).data);
    }

    @Test
    public void applyPatch_unknown_data_operation_suggests_updating_the_sdk() throws Exception {
        Message message = decode("{ \"serial\": \"s1\", \"data\": \"x\" }");
        Message patch = patchOf("{ \"data\": [{ \"op\": \"insert\", \"path\": \"/a\", \"data\": \"y\" }] }");

        ErrorInfo error = assertThrows(AblyException.class, () -> Message.applyPatch(message, patch)).errorInfo;

        assertEquals(40038, error.code);
        assertTrue(error.message, error.message.contains("update the SDK"));
    }

    @Test
    public void checkPatchMessage_accepts_valid_header_operations() throws Exception {
        MessagePatchSupport.checkPatchMessage(toSend(
            MessagePatchHeaderOperation.set("s", "v"),
            MessagePatchHeaderOperation.set("n", 1.5),
            MessagePatchHeaderOperation.set("b", true),
            MessagePatchHeaderOperation.remove("r")
        ), null);
    }

    @Test
    public void checkPatchMessage_rejects_header_value_that_json_cannot_hold() {
        for (double value : new double[] { Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY }) {
            ErrorInfo error = checkFails(toSend(MessagePatchHeaderOperation.set("h", value)));

            assertEquals(String.valueOf(value), 40039, error.code);
            assertEquals(400, error.statusCode);
        }
    }

    @Test
    public void checkPatchMessage_rejects_header_operation_without_key_or_with_unknown_op() throws Exception {
        assertEquals(40039, checkFails(toSend(MessagePatchHeaderOperation.set(null, "v"))).code);
        assertEquals(40039, checkFails(toSend(MessagePatchHeaderOperation.remove(null))).code);

        // A received operation can carry an op that this SDK does not know.
        MessagePatchHeaderOperation unknown =
            patchOf("{ \"extras\": { \"headers\": [{ \"op\": \"rename\", \"key\": \"h\" }] } }").patches.extras.headers[0];
        assertEquals(40039, checkFails(toSend(unknown)).code);
    }

    private static JsonObject wireForm(MessagePatchDataOperation op) {
        JsonArray ops = MessagePatchSupport.toJsonTree(new MessagePatches(op)).getAsJsonArray("data");
        return ops.get(0).getAsJsonObject();
    }

    @Test
    public void data_operation_has_at_most_one_of_its_data_fields() {
        assertThrows(IllegalArgumentException.class, () -> new MessagePatchDataOperation(
            MessagePatchDataOperation.SET, null, "text", null, new byte[] { 1 }, null));
    }

    @Test
    public void set_factories_send_primitives_as_json_and_binary_as_base64() {
        assertEquals(JsonParser.parseString("{ \"op\": \"set\", \"path\": \"/n\", \"data\": \"1.5\", \"encoding\": \"json\" }"),
            wireForm(MessagePatchDataOperation.set("/n", 1.5)));
        assertEquals(JsonParser.parseString("{ \"op\": \"set\", \"path\": \"/n\", \"data\": \"42\", \"encoding\": \"json\" }"),
            wireForm(MessagePatchDataOperation.set("/n", 42)));
        assertEquals(JsonParser.parseString("{ \"op\": \"set\", \"path\": \"/b\", \"data\": \"false\", \"encoding\": \"json\" }"),
            wireForm(MessagePatchDataOperation.set("/b", false)));
        assertEquals(JsonParser.parseString("{ \"op\": \"set\", \"path\": \"/z\", \"data\": \"null\", \"encoding\": \"json\" }"),
            wireForm(MessagePatchDataOperation.set("/z", (JsonElement) null)));
        assertEquals(JsonParser.parseString("{ \"op\": \"set\", \"data\": \"AQI=\", \"encoding\": \"base64\" }"),
            wireForm(MessagePatchDataOperation.set(new byte[] { 1, 2 })));
    }

    @Test
    public void checkPatchMessage_rejects_a_value_that_json_cannot_hold() {
        Message message = new Message();
        message.serial = "s1";
        message.patches = new MessagePatches(MessagePatchDataOperation.set("/n", Double.NaN));

        assertEquals(40039, checkFails(message).code);
    }
}
