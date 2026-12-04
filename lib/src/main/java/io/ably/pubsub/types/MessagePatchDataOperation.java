package io.ably.pubsub.types;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonPrimitive;

/**
 * An operation that changes a message's data, or a value inside it.
 * <p>
 * Build one with {@link #set}, {@link #append} or {@link #remove}, and send it in the
 * {@link MessagePatches} of a message passed to {@code patchMessage}.
 * <p>
 * The value that the operation uses is in at most one of {@link #stringData}, {@link #jsonData} and
 * {@link #binaryData}.
 * <p>
 * A received operation is left as it was received: a JSON value stays as its JSON text in {@link #stringData},
 * with the {@code encoding} {@code json}, so that it can be parsed into the type of the value it changes. Only
 * binary data is decoded, to {@link #binaryData}.
 * An operation whose {@code op} this SDK does not know is kept with its {@code op}.
 * <p>
 * Spec: MPD1, MPD2
 */
public class MessagePatchDataOperation {

    /** Sets a value, adding it if absent. */
    public static final String SET = "set";

    /** Appends a string to a string value. */
    public static final String APPEND = "append";

    /** Removes a value. */
    public static final String REMOVE = "remove";

    /**
     * The operation: {@link #SET}, {@link #APPEND} or {@link #REMOVE}.
     * <p>
     * Spec: MPD2a
     */
    public final String op;

    /**
     * A JSON Pointer (RFC 6901) to a value inside the message's data, such as {@code /content/0/text};
     * null for the whole of the data.
     * <p>
     * Spec: MPD2b
     */
    public final String path;

    /**
     * The string that the operation sets or appends, or null. On receipt, it holds JSON text if
     * {@link #encoding} is {@code json}.
     * <p>
     * Spec: MPD2c
     */
    public final String stringData;

    /**
     * The JSON value that the operation sets, or null. It is sent as its JSON text, with the {@code encoding}
     * {@code json}. A received JSON value is in {@link #stringData} instead, as JSON text.
     * <p>
     * Spec: MPD2c, MPD3c
     */
    public final JsonElement jsonData;

    /**
     * The binary data that the operation sets as, or appends to, the whole of the message's data, or null. Only
     * an operation without a {@link #path} has binary data.
     * <p>
     * Spec: MPD2c
     */
    public final byte[] binaryData;

    /**
     * Null for an operation built by this SDK's factories. On receipt, {@code json} if {@link #stringData} holds
     * JSON text; a received {@code set} without a {@link #path} can carry any encoding that a message's data can,
     * such as {@code cipher+aes-128-cbc}.
     * <p>
     * Spec: MPD2d
     */
    public final String encoding;

    /**
     * For internal use by the SDK: build an operation with {@link #set}, {@link #append} or {@link #remove}.
     *
     * @throws IllegalArgumentException if more than one of the data fields is given.
     */
    MessagePatchDataOperation(String op, String path, String stringData, JsonElement jsonData, byte[] binaryData,
                              String encoding) {
        int count = (stringData != null ? 1 : 0) + (jsonData != null ? 1 : 0) + (binaryData != null ? 1 : 0);
        if (count > 1) {
            throw new IllegalArgumentException("A patch operation has at most one of stringData, jsonData and " +
                "binaryData");
        }
        this.op = op;
        this.path = path;
        this.stringData = stringData;
        this.jsonData = jsonData;
        this.binaryData = binaryData;
        this.encoding = encoding;
    }

    /** Whether the operation has data, in any of the data fields. */
    boolean hasData() {
        return stringData != null || jsonData != null || binaryData != null;
    }

    /**
     * An operation that sets the value at {@code path}, or the whole of the data if {@code path} is null, to
     * the string {@code value}.
     *
     * @param path a JSON Pointer, such as {@code /status}, or {@code /list/-} to add an array element.
     */
    public static MessagePatchDataOperation set(String path, String value) {
        return new MessagePatchDataOperation(SET, path, value, null, null, null);
    }

    /**
     * An operation that sets the value at {@code path}, or the whole of the data if {@code path} is null, to
     * the JSON value {@code value}. A null {@code value} sets JSON {@code null}.
     *
     * @param path a JSON Pointer, such as {@code /status}, or {@code /list/-} to add an array element.
     */
    public static MessagePatchDataOperation set(String path, JsonElement value) {
        return new MessagePatchDataOperation(SET, path, null, value == null ? JsonNull.INSTANCE : value, null, null);
    }

    /**
     * An operation that sets the value at {@code path}, or the whole of the data if {@code path} is null, to
     * the JSON boolean {@code value}.
     */
    public static MessagePatchDataOperation set(String path, boolean value) {
        return set(path, new JsonPrimitive(value));
    }

    /**
     * An operation that sets the value at {@code path}, or the whole of the data if {@code path} is null, to
     * the JSON number {@code value}.
     */
    public static MessagePatchDataOperation set(String path, long value) {
        return set(path, new JsonPrimitive(value));
    }

    /**
     * An operation that sets the value at {@code path}, or the whole of the data if {@code path} is null, to
     * the JSON number {@code value}, which must be finite.
     */
    public static MessagePatchDataOperation set(String path, double value) {
        return set(path, new JsonPrimitive(value));
    }

    /**
     * An operation that sets the whole of the data to the binary {@code value}.
     */
    public static MessagePatchDataOperation set(byte[] value) {
        return new MessagePatchDataOperation(SET, null, null, null, value, null);
    }

    /**
     * An operation that appends {@code text} to the string at {@code path}, or to the whole of the data if
     * {@code path} is null.
     */
    public static MessagePatchDataOperation append(String path, String text) {
        return new MessagePatchDataOperation(APPEND, path, text, null, null, null);
    }

    /**
     * An operation that appends {@code bytes} to the whole of the data, which must be binary or absent.
     */
    public static MessagePatchDataOperation append(byte[] bytes) {
        return new MessagePatchDataOperation(APPEND, null, null, null, bytes, null);
    }

    /**
     * An operation that removes the value at {@code path}.
     */
    public static MessagePatchDataOperation remove(String path) {
        return new MessagePatchDataOperation(REMOVE, path, null, null, null, null);
    }

    @Override
    public String toString() {
        String data = stringData != null ? stringData
            : jsonData != null ? jsonData.toString()
            : binaryData != null ? "<" + binaryData.length + " bytes>"
            : null;
        return "MessagePatchDataOperation{op=" + op + ", path=" + path + ", data=" + data +
            ", encoding=" + encoding + '}';
    }
}
