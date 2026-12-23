package io.ably.pubsub.types;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.internal.bind.TypeAdapters;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import io.ably.pubsub.util.Base64Coder;
import io.ably.pubsub.util.Serialisation;
import org.msgpack.core.MessagePacker;
import org.msgpack.value.Value;
import org.msgpack.value.ValueFactory;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Message patches: checking and encoding them to send, decoding received ones, and applying them.
 * <p>
 * For internal use by the SDK.
 */
public final class MessagePatchSupport {

    private MessagePatchSupport() {}

    private static final String OP = "op";
    private static final String PATH = "path";
    private static final String DATA = "data";
    private static final String ENCODING = "encoding";
    private static final String EXTRAS = "extras";
    private static final String HEADERS = "headers";
    private static final String KEY = "key";
    private static final String VALUE = "value";
    private static final String USER_CLAIM = "userClaim";
    private static final String PRIVILEGED = "privileged";
    private static final String JSON = "json";
    private static final String BASE64 = "base64";
    private static final String END_OF_ARRAY = "-";

    private static final String REMEDIATION = "Your copy of the message differs from the version the patch applies " +
        "to: fetch the latest version with getMessage(serial), and apply later patches to it.";
    private static final String UNKNOWN_REMEDIATION = "The patch uses an operation this SDK does not know: fetch " +
        "the latest version of the message with getMessage(serial), or update the SDK.";
    private static final String NOT_A_CONTAINER =
        "a patch operation with a path requires the message data to be a JSON object or array";
    private static final String INVALID_DATA = "the message data is not valid JSON";

    /** Data and the encoding that goes with it, for message data or the data of an operation. */
    private static final class DataWithEncoding {
        final Object data;
        final String encoding;

        DataWithEncoding(Object data, String encoding) {
            this.data = data;
            this.encoding = encoding;
        }
    }

    /** JSON text of a value, as compact as JSON allows, keeping its characters and its null members. */
    private static final Gson gson = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    // ---- Sending ----

    /**
     * Checks that {@code message} can be sent by {@code patchMessage} on a channel with {@code options}:
     * that the channel has no cipher (RSL15h, RTL32g), and that every operation can be sent (MPD3).
     *
     * @throws AblyException with code 40000 if the channel has a cipher, 40003 if the message has no patches, and 40039
     * if an operation cannot be sent.
     */
    public static void checkPatchMessage(Message message, ChannelOptions options) throws AblyException {
        if (options != null && options.encrypted) {
            throw AblyException.fromErrorInfo(new ErrorInfo(
                "Unable to patch a message on a channel with encryption enabled, as patches cannot be " +
                "encrypted: use updateMessage to change the message", 400, 40000));
        }
        MessagePatches patches = message.patches;
        if (patches == null) {
            throw AblyException.fromErrorInfo(new ErrorInfo(
                "A patch requires the changes in the patches field of the message", 400, 40003));
        }
        if (patches.data != null) {
            for (int i = 0; i < patches.data.length; i++) {
                checkDataOperation(patches.data[i], i);
            }
        }
        if (patches.extras != null && patches.extras.headers != null) {
            for (int i = 0; i < patches.extras.headers.length; i++) {
                checkHeaderOperation(patches.extras.headers[i], i);
            }
        }
    }

    private static void checkHeaderOperation(MessagePatchHeaderOperation op, int index) throws AblyException {
        if (op == null) {
            throw invalid("Header patch operation " + index + " is null");
        }
        boolean isSet = MessagePatchHeaderOperation.SET.equals(op.op);
        if (!isSet && !MessagePatchHeaderOperation.REMOVE.equals(op.op)) {
            throw invalid("Unknown header patch operation " + quote(String.valueOf(op.op)) + " in header patch " +
                "operation " + index + ": use set or remove");
        }
        if (op.key == null) {
            throw invalid("Header patch operation " + index + " (" + op.op + ") requires a key");
        }
        String where = "Header patch operation " + index + " (" + op.op + " of " + quote(op.key) + ")";
        if (!isSet) {
            if (op.value != null) throw invalid(where + " has no value");
            return;
        }
        JsonPrimitive value = op.value;
        if (value == null) {
            throw invalid(where + " requires a value that is a string, number or boolean");
        }
        if (value.isNumber()) {
            double number = value.getAsDouble();
            if (Double.isNaN(number) || Double.isInfinite(number)) {
                throw invalid(where + " has a value that cannot be sent as JSON: " + value.getAsNumber());
            }
        }
    }

    private static void checkDataOperation(MessagePatchDataOperation op, int index) throws AblyException {
        if (op == null) {
            throw invalid("Patch operation " + index + " is null");
        }
        String where = "Patch operation " + index + " (" + op.op + " at " + quote(op.path == null ? "" : op.path) + ")";
        if (MessagePatchDataOperation.SET.equals(op.op)) {
            if (!op.hasData()) {
                throw invalid(where + " requires data: use JsonNull.INSTANCE to set JSON null");
            }
            encodeValue(op, where);
        } else if (MessagePatchDataOperation.APPEND.equals(op.op)) {
            if ((op.stringData == null && op.binaryData == null) || !isEmpty(op.encoding)) {
                throw invalid(where + " requires data that is a string, or binary without a path, with no " +
                    "encoding");
            }
            encodeValue(op, where);
        } else if (MessagePatchDataOperation.REMOVE.equals(op.op)) {
            if (op.hasData() || !isEmpty(op.encoding)) {
                throw invalid(where + " has no data or encoding");
            }
        } else {
            throw invalid("Unknown patch operation " + quote(String.valueOf(op.op)) + " in patch operation " + index +
                ": use set, append or remove");
        }
    }

    /**
     * The data and encoding of an operation as sent (MPD3): a string unchanged (MPD3a), binary as binary, which
     * the caller encodes for its protocol (MPD3e), and any other JSON value as its JSON text with the encoding
     * json (MPD3c). The data is a String or a byte[].
     */
    private static DataWithEncoding encodeValue(MessagePatchDataOperation op, String where) throws AblyException {
        String encoding = op.encoding;
        // MPD3b: the encoding supplied is absent or json, and binary data is only for an operation without a path,
        // with no encoding.
        if (!isEmpty(encoding) && !JSON.equals(encoding)) {
            throw invalid(where + " cannot be sent with the encoding " + quote(encoding) +
                ": the encoding of a patch operation must be absent or json");
        }
        if (op.binaryData != null) {
            if (!isEmpty(op.path) || !isEmpty(encoding)) {
                throw invalid(where + " cannot be sent with binary data: binary data can only set or append to " +
                    "the whole of the message data, with no path and no encoding");
            }
            return new DataWithEncoding(op.binaryData, null);
        }
        if (op.stringData != null) {
            return new DataWithEncoding(op.stringData, isEmpty(encoding) ? null : encoding);
        }
        return new DataWithEncoding(toJsonText(op.jsonData, where), JSON);
    }

    private static String toJsonText(JsonElement element, String where) throws AblyException {
        String text = gson.toJson(element);
        // Gson writes NaN and Infinity, which are not JSON.
        if (parseStrict(text) == null) {
            throw invalid(where + " has a value that cannot be sent as JSON: " + text);
        }
        return text;
    }

    // ---- Wire form ----

    /** The wire form of {@code patches}, with the value of each data operation encoded per MPD3. */
    static JsonObject toJsonTree(MessagePatches patches) {
        JsonObject json = new JsonObject();
        if (patches.data != null) {
            JsonArray ops = new JsonArray();
            for (MessagePatchDataOperation op : patches.data) {
                if (op != null) ops.add(dataOperationToJson(op));
            }
            json.add(DATA, ops);
        }
        if (patches.extras != null) {
            json.add(EXTRAS, extrasToJson(patches.extras));
        }
        return json;
    }

    private static JsonObject dataOperationToJson(MessagePatchDataOperation op) {
        JsonObject json = new JsonObject();
        if (op.op != null) json.addProperty(OP, op.op);
        if (op.path != null) json.addProperty(PATH, op.path);
        DataWithEncoding encoded = encodedData(op);
        if (encoded != null) {
            Object data = encoded.data;
            String encoding = encoded.encoding;
            if (data instanceof byte[]) {
                // MPD3e: binary as Base64 on the JSON protocol.
                data = Base64Coder.encodeToString((byte[]) data);
                encoding = isEmpty(encoding) ? BASE64 : encoding + "/" + BASE64;
            }
            json.addProperty(DATA, (String) data);
            if (encoding != null) json.addProperty(ENCODING, encoding);
        }
        return json;
    }

    /**
     * The data, a String or byte[], and encoding of an operation as sent, or null if it has no data (MPD3d).
     */
    private static DataWithEncoding encodedData(MessagePatchDataOperation op) {
        if (!op.hasData()) return null;
        try {
            return encodeValue(op, "");
        } catch (AblyException e) {
            // checkPatchMessage rejects such a value before it is sent; this serializes it for display.
            Object data = op.binaryData != null ? op.binaryData
                : op.stringData != null ? op.stringData : op.jsonData.toString();
            return new DataWithEncoding(data, op.encoding);
        }
    }

    /**
     * Writes {@code patches} as MessagePack, with the value of each data operation encoded per MPD3, binary as
     * MessagePack binary (MPD3e).
     */
    static void writeMsgpack(MessagePatches patches, MessagePacker packer) throws IOException {
        packer.packMapHeader((patches.data != null ? 1 : 0) + (patches.extras != null ? 1 : 0));
        if (patches.data != null) {
            packer.packString(DATA);
            int count = 0;
            for (MessagePatchDataOperation op : patches.data) {
                if (op != null) count++;
            }
            packer.packArrayHeader(count);
            for (MessagePatchDataOperation op : patches.data) {
                if (op == null) continue;
                DataWithEncoding encoded = encodedData(op);
                String encoding = encoded == null ? null : encoded.encoding;
                packer.packMapHeader((op.op != null ? 1 : 0) + (op.path != null ? 1 : 0) +
                    (encoded != null ? 1 : 0) + (encoding != null ? 1 : 0));
                if (op.op != null) packer.packString(OP).packString(op.op);
                if (op.path != null) packer.packString(PATH).packString(op.path);
                if (encoded != null) {
                    packer.packString(DATA);
                    if (encoded.data instanceof byte[]) {
                        byte[] bytes = (byte[]) encoded.data;
                        packer.packBinaryHeader(bytes.length).writePayload(bytes);
                    } else {
                        packer.packString((String) encoded.data);
                    }
                }
                if (encoding != null) packer.packString(ENCODING).packString(encoding);
            }
        }
        if (patches.extras != null) {
            packer.packString(EXTRAS);
            Serialisation.gsonToMsgpack(extrasToJson(patches.extras), packer);
        }
    }

    private static JsonObject extrasToJson(MessagePatchExtras extras) {
        JsonObject json = new JsonObject();
        if (extras.headers != null) {
            JsonArray headers = new JsonArray();
            for (MessagePatchHeaderOperation op : extras.headers) {
                if (op == null) continue;
                JsonObject header = new JsonObject();
                if (op.op != null) header.addProperty(OP, op.op);
                if (op.key != null) header.addProperty(KEY, op.key);
                if (op.value != null) header.add(VALUE, op.value);
                headers.add(header);
            }
            json.add(HEADERS, headers);
        }
        if (extras.userClaim != null) {
            JsonObject userClaim = new JsonObject();
            if (extras.userClaim.op != null) userClaim.addProperty(OP, extras.userClaim.op);
            if (extras.userClaim.value != null) userClaim.addProperty(VALUE, extras.userClaim.value);
            json.add(USER_CLAIM, userClaim);
        }
        if (extras.privileged != null) {
            JsonObject privileged = new JsonObject();
            if (extras.privileged.op != null) privileged.addProperty(OP, extras.privileged.op);
            json.add(PRIVILEGED, privileged);
        }
        return json;
    }

    /** Decodes the wire form of a received patch, decoding the data of each data operation (MPD4). */
    static MessagePatches read(JsonElement element) {
        return read(element, null);
    }

    /**
     * Decodes the wire form of a received patch. {@code binaryData}, if not null, holds the binary data of each
     * data operation that has it, by index, which the wire form cannot hold as binary.
     */
    private static MessagePatches read(JsonElement element, Map<Integer, byte[]> binaryData) {
        if (!(element instanceof JsonObject)) return null;
        JsonObject json = (JsonObject) element;
        MessagePatches patches = new MessagePatches();
        JsonElement data = json.get(DATA);
        if (data instanceof JsonArray) {
            List<MessagePatchDataOperation> ops = new ArrayList<>();
            int index = 0;
            for (JsonElement op : (JsonArray) data) {
                if (!(op instanceof JsonObject)) continue;
                byte[] binary = binaryData == null ? null : binaryData.get(index);
                ops.add(readDataOperation((JsonObject) op, binary));
                index++;
            }
            patches.data = ops.toArray(new MessagePatchDataOperation[0]);
        }
        JsonElement extras = json.get(EXTRAS);
        if (extras instanceof JsonObject) {
            patches.extras = readExtras((JsonObject) extras);
        }
        return patches;
    }

    private static MessagePatchDataOperation readDataOperation(JsonObject json, byte[] binaryData) {
        JsonElement rawData = json.get(DATA);
        Object data = binaryData != null ? binaryData
            : rawData instanceof JsonPrimitive && ((JsonPrimitive) rawData).isString() ? rawData.getAsString()
            : rawData == null || rawData.isJsonNull() ? null
            : rawData;
        DataWithEncoding decoded = decodeData(data, readString(json, ENCODING));
        Object value = decoded.data;
        String stringData = null;
        JsonElement jsonData = null;
        byte[] bytes = null;
        if (value instanceof byte[]) {
            bytes = (byte[]) value;
        } else if (value instanceof JsonPrimitive && ((JsonPrimitive) value).isString()) {
            // A JSON string is held as a string, as a string sent without an encoding is.
            stringData = ((JsonPrimitive) value).getAsString();
        } else if (value instanceof JsonElement) {
            jsonData = (JsonElement) value;
        } else if (value != null) {
            stringData = (String) value;
        }
        return new MessagePatchDataOperation(readString(json, OP), readString(json, PATH), stringData, jsonData,
            bytes, decoded.encoding);
    }

    /**
     * MPD4: decodes the data of a received operation as a message's data is decoded (RSL6a), so that a JSON value
     * of any type is decoded, binary is decoded from Base64, and chained transforms are decoded in reverse order.
     * A transform that fails is left, with the rest of the encoding, as it is for a message's data (RSL6b). The
     * data is never delta decoded: it is decoded with a context of its own, which has no base payload.
     */
    private static DataWithEncoding decodeData(Object data, String encoding) {
        if (isEmpty(encoding) || !(data instanceof String || data instanceof byte[])) {
            return new DataWithEncoding(data, isEmpty(encoding) ? null : encoding);
        }
        Message decoded = new Message();
        decoded.data = data;
        decoded.encoding = encoding;
        try {
            decoded.decode(null, new DecodingContext());
        } catch (MessageDecodeException | RuntimeException e) {
            // RSL6b: the data and encoding are left as they were when the transform failed.
        }
        return new DataWithEncoding(decoded.data, decoded.encoding);
    }

    private static MessagePatchExtras readExtras(JsonObject json) {
        MessagePatchExtras extras = new MessagePatchExtras();
        JsonElement headers = json.get(HEADERS);
        if (headers instanceof JsonArray) {
            List<MessagePatchHeaderOperation> ops = new ArrayList<>();
            for (JsonElement element : (JsonArray) headers) {
                if (!(element instanceof JsonObject)) continue;
                JsonObject header = (JsonObject) element;
                ops.add(new MessagePatchHeaderOperation(readString(header, OP), readString(header, KEY),
                    readHeaderValue(header.get(VALUE))));
            }
            extras.headers = ops.toArray(new MessagePatchHeaderOperation[0]);
        }
        JsonElement userClaim = json.get(USER_CLAIM);
        if (userClaim instanceof JsonObject) {
            extras.userClaim = new MessagePatchUserClaimOperation(readString((JsonObject) userClaim, OP),
                readString((JsonObject) userClaim, VALUE));
        }
        JsonElement privileged = json.get(PRIVILEGED);
        if (privileged instanceof JsonObject) {
            extras.privileged = new MessagePatchPrivilegedOperation(readString((JsonObject) privileged, OP));
        }
        return extras;
    }

    /** A received header value, or null if it is absent or not a string, number or boolean. */
    private static JsonPrimitive readHeaderValue(JsonElement value) {
        if (!(value instanceof JsonPrimitive)) return null;
        JsonPrimitive primitive = (JsonPrimitive) value;
        if (!primitive.isNumber()) return primitive;
        // A number, as a Long or a Double rather than Gson's lazily parsed one, so that it is sent again as a
        // number over MessagePack.
        BigDecimal number = primitive.getAsBigDecimal();
        try {
            return new JsonPrimitive(number.longValueExact());
        } catch (ArithmeticException e) {
            return new JsonPrimitive(number.doubleValue());
        }
    }

    private static String readString(JsonObject json, String key) {
        JsonElement element = json.get(key);
        return element instanceof JsonPrimitive ? element.getAsString() : null;
    }

    /** Decodes the MessagePack form of a received patch, in which binary data is MessagePack binary (MPD4). */
    static MessagePatches readMsgpack(Value value) {
        Map<Integer, byte[]> binaryData = new HashMap<>();
        Value ops = value.isMapValue() ? value.asMapValue().map().get(ValueFactory.newString(DATA)) : null;
        if (ops != null && ops.isArrayValue()) {
            int index = 0;
            for (Value op : ops.asArrayValue()) {
                if (!op.isMapValue()) continue;
                Value data = op.asMapValue().map().get(ValueFactory.newString(DATA));
                if (data != null && data.isBinaryValue()) binaryData.put(index, data.asBinaryValue().asByteArray());
                index++;
            }
        }
        return read(Serialisation.msgpackToGson(value), binaryData);
    }

    // ---- Applying ----

    /** An operation that cannot be applied; the caller adds which one. */
    private static final class PatchFailure extends Exception {
        PatchFailure(String message) {
            super(message);
        }
    }

    /** A data operation with a path, in the form it is applied: value is its data as a JSON value, or null. */
    private static final class Op {
        final String op;
        final String path;
        final JsonElement value;

        Op(String op, String path, JsonElement value) {
            this.op = op;
            this.path = path;
            this.value = value;
        }
    }

    static Message applyPatch(Message message, Message patch) throws AblyException {
        checkPatch(message, patch);
        Object data = message.data;
        String encoding = message.encoding;
        MessageExtras extras = message.extras;
        MessagePatches patches = patch.patches;
        if (patches != null) {
            if (patches.data != null) {
                DataWithEncoding result = applyData(new DataWithEncoding(data, encoding), patches.data);
                data = result.data;
                encoding = result.encoding;
            }
            if (patches.extras != null) {
                extras = applyExtras(extras, patches.extras);
            }
        }
        Message patched = message.copy();
        patched.action = MessageAction.MESSAGE_UPDATE;
        patched.version = patch.version;
        patched.data = data;
        patched.encoding = encoding;
        patched.extras = extras;
        patched.patches = null;
        return patched;
    }

    private static void checkPatch(Message message, Message patch) throws AblyException {
        if (patch.action != MessageAction.MESSAGE_PATCH) {
            String action = patch.action == null ? "unknown" : patch.action.name();
            throw patchError("Unable to apply a " + action + " message as a patch: only a message whose action is " +
                "MESSAGE_PATCH can be applied", "Replace your copy of the message with a message of any other action.");
        }
        if (!Objects.equals(message.serial, patch.serial)) {
            throw patchError("Unable to apply a patch to message " + message.serial + ": the patch is for message " +
                patch.serial, "Look up your copy of the message with the patch's serial.");
        }
    }

    /** TM9a, TM9b: a patch that is not for the message. */
    private static AblyException patchError(String message, String remediation) {
        return AblyException.fromErrorInfo(new ErrorInfo(message + ". " + remediation, 400, 40000));
    }

    /** TM9e: an operation that cannot be applied. */
    private static AblyException operationError(String message, String remediation) {
        return AblyException.fromErrorInfo(new ErrorInfo(message + ". " + remediation, 400, 40038));
    }

    private static DataWithEncoding applyData(DataWithEncoding current, MessagePatchDataOperation[] ops)
        throws AblyException {
        for (int index = 0; index < ops.length; index++) {
            MessagePatchDataOperation raw = ops[index];
            if (raw == null) continue;
            String path = raw.path == null ? "" : raw.path;
            // TM9f1
            if (!MessagePatchDataOperation.SET.equals(raw.op) && !MessagePatchDataOperation.APPEND.equals(raw.op) &&
                !MessagePatchDataOperation.REMOVE.equals(raw.op)) {
                throw operationError("Unable to apply data patch operation " + index + ": unknown operation " +
                    quote(String.valueOf(raw.op)), UNKNOWN_REMEDIATION);
            }
            try {
                // A received set without data, which JSON null is not: it is sent as "null" with the encoding json.
                if (MessagePatchDataOperation.SET.equals(raw.op) && !raw.hasData()) {
                    throw new PatchFailure("a set patch operation requires data");
                }
                if (!path.isEmpty()) {
                    current = new DataWithEncoding(applyAtPath(current.data, toOp(raw)), current.encoding);
                } else if (MessagePatchDataOperation.SET.equals(raw.op)) {
                    current = setWhole(raw);
                } else {
                    current = new DataWithEncoding(applyToWhole(current.data, current.encoding, raw), null);
                }
            } catch (PatchFailure e) {
                throw operationError("Unable to apply data patch operation " + index + " (" + raw.op + " at " + quote(path) +
                    "): " + e.getMessage(), REMEDIATION);
            }
        }
        return current;
    }

    /** An operation with a path, in the form it is applied. */
    private static Op toOp(MessagePatchDataOperation raw) throws PatchFailure {
        // TM9f1: an encoding is left only on data that could not be decoded (MPD4).
        if (!isEmpty(raw.encoding)) {
            throw new PatchFailure("its data could not be decoded from the encoding " + quote(raw.encoding));
        }
        String path = raw.path == null ? "" : raw.path;
        // TM9f3i
        if (raw.binaryData != null) {
            throw new PatchFailure("an operation with a path cannot have binary data");
        }
        // TM9f3h
        if (raw.stringData != null) {
            return new Op(raw.op, path, new JsonPrimitive(raw.stringData));
        }
        if (raw.jsonData != null) {
            return new Op(raw.op, path, jsonValue(raw.jsonData));
        }
        return new Op(raw.op, path, null);
    }

    /**
     * TM9f2a: the data and encoding that a set without a path gives, which are the operation's, whatever they are.
     */
    private static DataWithEncoding setWhole(MessagePatchDataOperation raw) throws PatchFailure {
        String encoding = isEmpty(raw.encoding) ? null : raw.encoding;
        if (raw.jsonData != null) {
            return new DataWithEncoding(messageData(encoding == null ? jsonValue(raw.jsonData) : raw.jsonData),
                encoding);
        }
        return new DataWithEncoding(raw.stringData != null ? raw.stringData : raw.binaryData, encoding);
    }

    /** {@code value}, checked to be a value that JSON can hold. */
    private static JsonElement jsonValue(JsonElement value) throws PatchFailure {
        // Gson writes NaN and Infinity, which are not JSON.
        if (parseStrict(gson.toJson(value)) == null) throw new PatchFailure("its value cannot be held as JSON");
        return value;
    }

    /**
     * A decoded JSON value as a message's data: null for JSON null, a String for a string, and otherwise the
     * JsonElement.
     */
    private static Object messageData(JsonElement value) {
        if (value.isJsonNull()) return null;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) return value.getAsString();
        return value;
    }

    private static Object applyToWhole(Object data, String encoding, MessagePatchDataOperation op) throws PatchFailure {
        if (MessagePatchDataOperation.APPEND.equals(op.op)) {
            boolean isString = op.stringData != null;
            boolean isBinary = op.binaryData != null;
            if (!isEmpty(op.encoding) || !(isString || isBinary)) {
                throw new PatchFailure("an append patch operation without a path requires a string or binary value " +
                    "with no encoding");
            }
            // TM9f2b: as with message.append, appending to no data gives the value.
            if (data == null) {
                return isString ? op.stringData : op.binaryData;
            }
            // TM9f2c
            if (isEmpty(encoding) && isString && data instanceof String) {
                return data + op.stringData;
            }
            if (isEmpty(encoding) && isBinary && data instanceof byte[]) {
                byte[] head = (byte[]) data;
                byte[] tail = op.binaryData;
                byte[] joined = new byte[head.length + tail.length];
                System.arraycopy(head, 0, joined, 0, head.length);
                System.arraycopy(tail, 0, joined, head.length, tail.length);
                return joined;
            }
            throw new PatchFailure("an append patch operation without a path requires the message data and the " +
                "operation data to both be strings, or both be binary");
        }
        // TM9f2d
        throw new PatchFailure("a remove patch operation requires a path");
    }

    private static Object applyAtPath(Object data, Op op) throws PatchFailure {
        // TM9f5: JSON text held as a string is parsed, patched as a JSON value, and written back as JSON text.
        if (data instanceof String) {
            JsonElement value = parseStrict((String) data);
            // TM9f5c
            if (value == null) throw new PatchFailure(INVALID_DATA);
            return toText(applyToContainer(value, op));
        }
        return applyToContainer(data, op);
    }

    private static JsonElement applyToContainer(Object data, Op op) throws PatchFailure {
        // TM9f3
        if (!(data instanceof JsonObject) && !(data instanceof JsonArray)) throw new PatchFailure(NOT_A_CONTAINER);
        return applyAt((JsonElement) data, parsePath(op.path), 0, op);
    }

    /**
     * A JSON value as compact JSON text (TM9f5a), writing every string, including a member name, as its JSON string
     * (TM9f5d).
     */
    private static String toText(JsonElement value) {
        StringBuilder out = new StringBuilder();
        writeText(value, out);
        return out.toString();
    }

    private static void writeText(JsonElement value, StringBuilder out) {
        if (value instanceof JsonObject) {
            out.append('{');
            String separator = "";
            for (Map.Entry<String, JsonElement> member : ((JsonObject) value).entrySet()) {
                out.append(separator).append(quote(member.getKey())).append(':');
                writeText(member.getValue(), out);
                separator = ",";
            }
            out.append('}');
        } else if (value instanceof JsonArray) {
            out.append('[');
            String separator = "";
            for (JsonElement element : (JsonArray) value) {
                out.append(separator);
                writeText(element, out);
                separator = ",";
            }
            out.append(']');
        } else if (value instanceof JsonPrimitive && ((JsonPrimitive) value).isString()) {
            out.append(quote(value.getAsString()));
        } else {
            // A number, as it was written, true, false or null.
            out.append(gson.toJson(value));
        }
    }

    /** Applies {@code op} inside {@code container}, copying each object and array on the path. */
    private static JsonElement applyAt(JsonElement container, List<String> tokens, int index, Op op) throws PatchFailure {
        String token = tokens.get(index);
        if (index < tokens.size() - 1) {
            // Every token but the last locates the target.
            if (container instanceof JsonArray) {
                JsonArray array = (JsonArray) container;
                int i = parseIndex(token);
                if (i < 0 || i >= array.size()) throw new PatchFailure(pathNotFound(op.path));
                JsonArray copy = copyOf(array);
                copy.set(i, applyAt(requireContainer(array.get(i), op.path), tokens, index + 1, op));
                return copy;
            }
            if (container instanceof JsonObject) {
                JsonObject object = (JsonObject) container;
                if (!object.has(token)) throw new PatchFailure(pathNotFound(op.path));
                JsonObject copy = copyOf(object);
                copy.add(token, applyAt(requireContainer(object.get(token), op.path), tokens, index + 1, op));
                return copy;
            }
            throw new PatchFailure(parentNotContainer(op.path));
        }
        if (container instanceof JsonArray) {
            return updateArray((JsonArray) container, token, op);
        }
        if (container instanceof JsonObject) {
            return updateObject((JsonObject) container, token, op);
        }
        throw new PatchFailure(parentNotContainer(op.path));
    }

    private static JsonElement requireContainer(JsonElement value, String path) throws PatchFailure {
        if (!(value instanceof JsonObject) && !(value instanceof JsonArray)) {
            throw new PatchFailure(parentNotContainer(path));
        }
        return value;
    }

    private static JsonArray copyOf(JsonArray array) {
        JsonArray copy = new JsonArray(array.size());
        copy.addAll(array);
        return copy;
    }

    private static JsonObject copyOf(JsonObject object) {
        JsonObject copy = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            copy.add(entry.getKey(), entry.getValue());
        }
        return copy;
    }

    private static JsonArray updateArray(JsonArray array, String token, Op op) throws PatchFailure {
        JsonArray elements = copyOf(array);
        if (END_OF_ARRAY.equals(token)) {
            if (!MessagePatchDataOperation.SET.equals(op.op)) throw new PatchFailure(endOfArrayNotSet(op));
            elements.add(treeValue(op));
            return elements;
        }
        int i = parseIndex(token);
        if (i < 0 || i >= elements.size()) throw new PatchFailure(pathNotFound(op.path));
        if (MessagePatchDataOperation.SET.equals(op.op)) {
            elements.set(i, treeValue(op));
        } else if (MessagePatchDataOperation.APPEND.equals(op.op)) {
            elements.set(i, appendString(elements.get(i), op));
        } else {
            elements.remove(i);
        }
        return elements;
    }

    private static JsonObject updateObject(JsonObject object, String key, Op op) throws PatchFailure {
        JsonObject fields = copyOf(object);
        if (MessagePatchDataOperation.SET.equals(op.op)) {
            // TM9f4: an ordinary member, whatever its name.
            fields.add(key, treeValue(op));
        } else if (MessagePatchDataOperation.APPEND.equals(op.op)) {
            if (!fields.has(key)) throw new PatchFailure(pathNotFound(op.path));
            fields.add(key, appendString(fields.get(key), op));
        } else {
            if (!fields.has(key)) throw new PatchFailure(pathNotFound(op.path));
            fields.remove(key);
        }
        return fields;
    }

    private static JsonElement appendString(JsonElement value, Op op) throws PatchFailure {
        if (!(value instanceof JsonPrimitive) || !((JsonPrimitive) value).isString()) {
            throw new PatchFailure("unable to append at path " + quote(op.path) + ": the value there is not a string");
        }
        requireStringValue(op);
        return new JsonPrimitive(value.getAsString() + op.value.getAsString());
    }

    private static void requireStringValue(Op op) throws PatchFailure {
        // TM9f3f
        if (!(op.value instanceof JsonPrimitive) || !((JsonPrimitive) op.value).isString()) {
            throw new PatchFailure("an append patch operation with a path requires data that is a string");
        }
    }

    /** TM9f3h: the value that an operation sets. */
    private static JsonElement treeValue(Op op) {
        return op.value;
    }

    /** Parses JSON text strictly, or returns null if it is not valid JSON. */
    private static JsonElement parseStrict(String text) {
        // Wrapped in an array, so that a strict reader accepts a top-level value of any type.
        JsonReader reader = new JsonReader(new StringReader("[" + text + "]"));
        reader.setLenient(false);
        try {
            JsonElement wrapped = TypeAdapters.JSON_ELEMENT.read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT || !wrapped.isJsonArray()) return null;
            JsonArray array = wrapped.getAsJsonArray();
            return array.size() == 1 ? array.get(0) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static MessageExtras applyExtras(MessageExtras extras, MessagePatchExtras ops) throws AblyException {
        JsonObject json = extras == null ? null : extras.asJsonObject();
        JsonObject result = applyHeaders(json, ops.headers);
        result = applyUserClaim(result, ops.userClaim);
        result = applyPrivileged(result, ops.privileged);
        if (result == json) return extras;
        if (result == null) return null;
        try {
            return MessageExtras.read(result);
        } catch (MessageDecodeException e) {
            return new MessageExtras(result);
        }
    }

    private static JsonObject applyHeaders(JsonObject extras, MessagePatchHeaderOperation[] ops) throws AblyException {
        if (ops == null || ops.length == 0) return extras;
        JsonElement existing = extras == null ? null : extras.get(HEADERS);
        JsonObject headers = existing instanceof JsonObject ? copyOf((JsonObject) existing) : new JsonObject();
        for (int index = 0; index < ops.length; index++) {
            MessagePatchHeaderOperation op = ops[index];
            if (op == null) continue;
            boolean isSet = MessagePatchHeaderOperation.SET.equals(op.op);
            if ((isSet || MessagePatchHeaderOperation.REMOVE.equals(op.op)) && op.key == null) {
                throw operationError("Unable to apply header patch operation " + index + " (" + op.op +
                    "): it has no key", REMEDIATION);
            }
            if (isSet) {
                headers.add(op.key, op.value == null ? JsonNull.INSTANCE : op.value);
            } else if (MessagePatchHeaderOperation.REMOVE.equals(op.op)) {
                if (!headers.has(op.key)) {
                    throw operationError("Unable to apply header patch operation " + index + " (remove of " +
                        quote(String.valueOf(op.key)) + "): the header does not exist", REMEDIATION);
                }
                headers.remove(op.key);
            } else {
                throw operationError("Unable to apply header patch operation " + index + ": unknown operation " +
                    quote(String.valueOf(op.op)), UNKNOWN_REMEDIATION);
            }
        }
        JsonObject result = extras == null ? new JsonObject() : copyOf(extras);
        result.add(HEADERS, headers);
        return result;
    }

    private static JsonObject applyUserClaim(JsonObject extras, MessagePatchUserClaimOperation op) throws AblyException {
        // Unlike a header, removing a claim the message does not have succeeds.
        if (op == null) return extras;
        JsonObject rest = extras == null ? new JsonObject() : copyOf(extras);
        rest.remove(USER_CLAIM);
        if (MessagePatchHeaderOperation.SET.equals(op.op)) {
            rest.add(USER_CLAIM, op.value == null ? JsonNull.INSTANCE : new JsonPrimitive(op.value));
            return rest;
        }
        if (MessagePatchHeaderOperation.REMOVE.equals(op.op)) {
            // TM9g4
            return rest.size() == 0 ? null : rest;
        }
        throw operationError("Unable to apply the user claim patch operation: unknown operation " +
            quote(String.valueOf(op.op)), UNKNOWN_REMEDIATION);
    }

    private static JsonObject applyPrivileged(JsonObject extras, MessagePatchPrivilegedOperation op) throws AblyException {
        // Removing privileged extras the message does not have succeeds.
        if (op == null) return extras;
        if (!MessagePatchHeaderOperation.REMOVE.equals(op.op)) {
            throw operationError("Unable to apply the privileged extras patch operation: unknown operation " +
                quote(String.valueOf(op.op)), UNKNOWN_REMEDIATION);
        }
        JsonObject rest = extras == null ? new JsonObject() : copyOf(extras);
        rest.remove(PRIVILEGED);
        // TM9g4
        return rest.size() == 0 ? null : rest;
    }

    private static String endOfArrayNotSet(Op op) {
        return "unable to " + op.op + " at path " + quote(op.path) + ": \"-\" can only be used to set a new array element";
    }

    private static String pathNotFound(String path) {
        return "path " + quote(path) + " does not exist in the message data";
    }

    private static String parentNotContainer(String path) {
        return "unable to apply a patch operation at path " + quote(path) + ": its parent is not an object or array";
    }

    /** A path's reference tokens, unescaped (RFC 6901). */
    private static List<String> parsePath(String path) throws PatchFailure {
        if (path.isEmpty() || path.charAt(0) != '/') throw new PatchFailure(invalidPath(path));
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '~' && (i + 1 >= path.length() || (path.charAt(i + 1) != '0' && path.charAt(i + 1) != '1'))) {
                throw new PatchFailure(invalidPath(path));
            }
        }
        List<String> tokens = new ArrayList<>();
        int start = 1;
        while (true) {
            int end = path.indexOf('/', start);
            String token = path.substring(start, end < 0 ? path.length() : end);
            tokens.add(token.replace("~1", "/").replace("~0", "~"));
            if (end < 0) return tokens;
            start = end + 1;
        }
    }

    private static String invalidPath(String path) {
        return "invalid path " + quote(path) + ": a patch operation path must be a JSON Pointer, such as /content/0/text";
    }

    /** An array index token, decimal digits without leading zeros (RFC 6901), or -1 if it is not one. */
    private static int parseIndex(String token) {
        if (token.isEmpty() || (token.length() > 1 && token.charAt(0) == '0')) return -1;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * A string as its JSON string (TM9f5d), escaped as Ably escapes it: {@code "}, {@code \} and control
     * characters, and no others.
     * Ably replaces invalid UTF-8 with U+FFFD, as a lone surrogate becomes here.
     */
    static String quote(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < ' ') {
                        out.append(String.format("\\u%04x", (int) c));
                    } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                        out.append(c).append(s.charAt(++i));
                    } else if (Character.isSurrogate(c)) {
                        out.append('�');
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.append('"').toString();
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    /** MPD3b, MPD3f: an operation that cannot be sent. */
    private static AblyException invalid(String message) {
        return AblyException.fromErrorInfo(new ErrorInfo(message, 400, 40039));
    }
}
