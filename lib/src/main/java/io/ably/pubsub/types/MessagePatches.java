package io.ably.pubsub.types;

/**
 * The changes that a message whose {@code action} is {@link MessageAction#MESSAGE_PATCH} makes to a
 * message: operations on values inside its JSON {@code data}, and on individual fields of its
 * {@code extras}.
 * <p>
 * Set it as the {@link Message#patches} of a message passed to {@code patchMessage}. A received patch
 * carries one in {@link Message#patches}; apply it to your copy of the message with
 * {@link Message#applyPatch(Message, Message)}.
 * <pre>{@code
 * Message message = new Message();
 * message.serial = serial;
 * message.patches = new MessagePatches(
 *     new MessagePatchDataOperation[] { MessagePatchDataOperation.append("/text", delta) },
 *     new MessagePatchExtras(MessagePatchHeaderOperation.set("status", "complete")));
 * channel.patchMessage(message);
 * }</pre>
 * <p>
 * Spec: MPA1, MPA2
 */
public class MessagePatches {

    /**
     * Operations that change the message's {@code data}, applied in order.
     * <p>
     * Spec: MPA2a
     */
    public MessagePatchDataOperation[] data;

    /**
     * Operations that change fields of the message's {@code extras}.
     * <p>
     * Spec: MPA2b
     */
    public MessagePatchExtras extras;

    public MessagePatches() {}

    public MessagePatches(MessagePatchDataOperation... data) {
        this.data = data;
    }

    public MessagePatches(MessagePatchDataOperation[] data, MessagePatchExtras extras) {
        this.data = data;
        this.extras = extras;
    }
}
