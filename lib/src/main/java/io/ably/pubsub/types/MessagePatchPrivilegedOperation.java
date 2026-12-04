package io.ably.pubsub.types;

/**
 * An operation that removes a message's {@code extras.privileged}. Only Ably sets it.
 * <p>
 * Spec: MPP1, MPP2
 */
public class MessagePatchPrivilegedOperation {

    /**
     * The operation, which is {@code remove}.
     * <p>
     * Spec: MPP2a
     */
    public final String op;

    /**
     * For internal use by the SDK, which creates this operation only when it receives one.
     */
    MessagePatchPrivilegedOperation(String op) {
        this.op = op;
    }

    @Override
    public String toString() {
        return "MessagePatchPrivilegedOperation{op=" + op + '}';
    }
}
