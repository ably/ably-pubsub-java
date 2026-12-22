package io.ably.pubsub.types;

/**
 * The operations of a patch on a message's {@code extras}.
 * <p>
 * Spec: MPA2b
 */
public class MessagePatchExtras {

    /**
     * Operations that change the message's {@code extras.headers}, applied in order.
     * <p>
     * Spec: MPA2b1
     */
    public MessagePatchHeaderOperation[] headers;

    /**
     * An operation that sets or removes the message's {@code extras.userClaim}. Only Ably sets it.
     * <p>
     * Spec: MPA2b2
     */
    public MessagePatchUserClaimOperation userClaim;

    /**
     * An operation that removes the message's {@code extras.privileged}. Only Ably sets it.
     * <p>
     * Spec: MPA2b3
     */
    public MessagePatchPrivilegedOperation privileged;

    public MessagePatchExtras() {}

    public MessagePatchExtras(MessagePatchHeaderOperation... headers) {
        this.headers = headers;
    }
}
