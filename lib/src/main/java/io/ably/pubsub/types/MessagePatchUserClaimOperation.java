package io.ably.pubsub.types;

/**
 * An operation that sets or removes a message's {@code extras.userClaim}. Only Ably sets it.
 * <p>
 * Spec: MPU1, MPU2
 */
public class MessagePatchUserClaimOperation {

    /**
     * The operation: {@code set} or {@code remove}.
     * <p>
     * Spec: MPU2a
     */
    public final String op;

    /**
     * The claim, for {@code set}.
     * <p>
     * Spec: MPU2b
     */
    public final String value;

    /**
     * For internal use by the SDK, which creates this operation only when it receives one.
     */
    MessagePatchUserClaimOperation(String op, String value) {
        this.op = op;
        this.value = value;
    }

    @Override
    public String toString() {
        return "MessagePatchUserClaimOperation{op=" + op + ", value=" + value + '}';
    }
}
