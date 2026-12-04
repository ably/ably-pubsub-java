package io.ably.pubsub.types;

import com.google.gson.JsonPrimitive;

/**
 * An operation that changes a header in a message's {@code extras.headers}.
 * <p>
 * Spec: MPH1, MPH2
 */
public class MessagePatchHeaderOperation {

    /** Sets the header, adding it if absent. */
    public static final String SET = "set";

    /** Removes the header. */
    public static final String REMOVE = "remove";

    /**
     * The operation: {@link #SET} or {@link #REMOVE}.
     * <p>
     * Spec: MPH2a
     */
    public final String op;

    /**
     * The name of the header.
     * <p>
     * Spec: MPH2b
     */
    public final String key;

    /**
     * The new value of the header, for {@code set}: a string, number or boolean; null for {@code remove}.
     * <p>
     * Spec: MPH2c
     */
    public final JsonPrimitive value;

    /**
     * For internal use by the SDK: build an operation with {@link #set} or {@link #remove}.
     */
    MessagePatchHeaderOperation(String op, String key, JsonPrimitive value) {
        this.op = op;
        this.key = key;
        this.value = value;
    }

    /** An operation that sets the header {@code key} to the string {@code value}. */
    public static MessagePatchHeaderOperation set(String key, String value) {
        return new MessagePatchHeaderOperation(SET, key, value == null ? null : new JsonPrimitive(value));
    }

    /** An operation that sets the header {@code key} to the boolean {@code value}. */
    public static MessagePatchHeaderOperation set(String key, boolean value) {
        return new MessagePatchHeaderOperation(SET, key, new JsonPrimitive(value));
    }

    /** An operation that sets the header {@code key} to the number {@code value}. */
    public static MessagePatchHeaderOperation set(String key, long value) {
        return new MessagePatchHeaderOperation(SET, key, new JsonPrimitive(value));
    }

    /** An operation that sets the header {@code key} to the number {@code value}, which must be finite. */
    public static MessagePatchHeaderOperation set(String key, double value) {
        return new MessagePatchHeaderOperation(SET, key, new JsonPrimitive(value));
    }

    /** An operation that removes the header {@code key}. */
    public static MessagePatchHeaderOperation remove(String key) {
        return new MessagePatchHeaderOperation(REMOVE, key, null);
    }

    @Override
    public String toString() {
        return "MessagePatchHeaderOperation{op=" + op + ", key=" + key + ", value=" + value + '}';
    }
}
