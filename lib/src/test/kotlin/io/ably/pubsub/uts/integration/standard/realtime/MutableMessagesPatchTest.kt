package io.ably.pubsub.uts.integration.standard.realtime

import com.google.gson.JsonPrimitive
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ably.pubsub.realtime.Channel
import io.ably.pubsub.realtime.ChannelState
import io.ably.pubsub.realtime.ConnectionState
import io.ably.pubsub.realtime.PubSubRealtimeClient
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.Callback
import io.ably.pubsub.types.ErrorInfo
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessageAction
import io.ably.pubsub.types.MessageExtras
import io.ably.pubsub.types.MessageOperation
import io.ably.pubsub.types.MessagePatchDataOperation
import io.ably.pubsub.types.MessagePatchExtras
import io.ably.pubsub.types.MessagePatchHeaderOperation
import io.ably.pubsub.types.MessagePatches
import io.ably.pubsub.types.PublishResult
import io.ably.pubsub.types.UpdateDeleteResult
import io.ably.pubsub.uts.infra.awaitChannelState
import io.ably.pubsub.uts.infra.awaitState
import io.ably.pubsub.uts.infra.integration.SandboxApp
import io.ably.pubsub.uts.infra.pollUntil
import io.ably.pubsub.uts.infra.unit.TestRealtimeClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Direct-sandbox integration tests of `RealtimeChannel#patchMessage` — ably-java's `Channel.patchMessage` —
 * and of applying a received patch with [Message.applyPatch]. One client patches; a subscriber on a second
 * connection receives the patch, applies it to its copy of the message, and compares the result with the
 * message that Ably stores.
 *
 * Each test runs once per protocol variant (JSON / msgpack) per the spec's `PROTOCOL` dimension.
 *
 * Source spec: the patch tests of `realtime/integration/mutable_messages_test.md`. Spec points: RTL32,
 * RTL32f, TM2v, TM9, MPD4.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MutableMessagesPatchTest {

    private lateinit var app: SandboxApp

    @BeforeAll
    fun setUpAll() = runBlocking {
        app = SandboxApp.create()
    }

    @AfterAll
    fun tearDownAll() = runBlocking {
        if (::app.isInitialized) app.delete()
    }

    /**
     * @UTS realtime/integration/RTL32/patch-message-observed-4
     */
    @ParameterizedTest(name = "useBinaryProtocol={0}")
    @ValueSource(booleans = [false, true])
    fun `RTL32, MPD4, TM9 - patch a message via realtime, observe and apply on subscriber`(useBinaryProtocol: Boolean) = runTest {
        val pair = connectedPair("mutable:rt-patch-" + UUID.randomUUID(), useBinaryProtocol)
        try {
            // Publish a message with JSON object data and headers
            pair.channelA.awaitPublish(Message().apply {
                name = "patchable"
                data = json("""{ "content": [{ "text": "Hel" }], "status": "draft", "tmp": true }""")
                extras = MessageExtras(json("""{ "headers": { "draft": "true", "author": "a" } }""").asJsonObject)
            })

            pollUntil(10.seconds, 200.milliseconds) { pair.received.size >= 1 }

            val original = pair.received[0]
            val serial = original.serial

            // Patch via realtime
            val patchResult = pair.channelA.awaitPatch(
                Message().apply {
                    this.serial = serial
                    patches = MessagePatches(
                        arrayOf(
                            MessagePatchDataOperation.append("/content/0/text", "lo"),
                            MessagePatchDataOperation.set("/status", "done"),
                            MessagePatchDataOperation.set("/count", 2L),
                            MessagePatchDataOperation.set("/content/-", json("""{ "text": "world" }""")),
                            MessagePatchDataOperation.remove("/tmp"),
                        ),
                        MessagePatchExtras(
                            MessagePatchHeaderOperation.set("status", "complete"),
                            MessagePatchHeaderOperation.remove("draft"),
                        ),
                    )
                },
                MessageOperation().apply { description = "patched content" },
            )

            // Wait for client B to receive the patch
            pollUntil(10.seconds, 200.milliseconds) { pair.received.size >= 2 }

            val patchMsg = pair.received[1]

            // Apply the patch to client B's copy of the message
            val patched = Message.applyPatch(original, patchMsg)

            // Read the message that Ably stores
            val stored = awaitVersion(pair.channelB, serial, patchResult)

            assertTrue(patchResult.versionSerial!!.isNotEmpty())

            // Client B received the patch, with its operations decoded per MPD4
            assertEquals(MessageAction.MESSAGE_PATCH, patchMsg.action)
            assertEquals(serial, patchMsg.serial)
            assertEquals(patchResult.versionSerial, patchMsg.version.serial)
            assertNotNull(patchMsg.patches)

            val ops = patchMsg.patches.data
            assertEquals(5, ops.size)
            assertEquals("append", ops[0].op)
            assertEquals("/content/0/text", ops[0].path)
            assertEquals("lo", ops[0].stringData)
            assertTrue(ops[0].encoding.isNullOrEmpty())
            assertEquals("set", ops[1].op)
            assertEquals("/status", ops[1].path)
            assertEquals("done", ops[1].stringData)
            assertTrue(ops[1].encoding.isNullOrEmpty())
            // MPD4a — JSON values stay as JSON text, with encoding "json"
            assertEquals("set", ops[2].op)
            assertEquals("/count", ops[2].path)
            assertEquals(json("2"), json(assertNotNull(ops[2].stringData)))
            assertEquals("json", ops[2].encoding)
            assertEquals("set", ops[3].op)
            assertEquals("/content/-", ops[3].path)
            assertEquals(json("""{ "text": "world" }"""), json(assertNotNull(ops[3].stringData)))
            assertEquals("json", ops[3].encoding)
            assertEquals("remove", ops[4].op)
            assertEquals("/tmp", ops[4].path)
            assertEquals(null, ops[4].stringData)

            val headers = patchMsg.patches.extras.headers
            assertEquals(2, headers.size)
            assertEquals("set", headers[0].op)
            assertEquals("status", headers[0].key)
            assertEquals(JsonPrimitive("complete"), headers[0].value)
            assertEquals("remove", headers[1].op)
            assertEquals("draft", headers[1].key)

            // Applying the patch gives the message that Ably stores
            assertEquals(serial, patched.serial)
            assertEquals(MessageAction.MESSAGE_UPDATE, patched.action)
            assertEquals(MessageAction.MESSAGE_UPDATE, stored.action)
            assertEquals(stored.version.serial, patched.version.serial)
            assertEquals(
                json("""{ "content": [{ "text": "Hello" }, { "text": "world" }], "status": "done", "count": 2 }"""),
                patched.data,
            )
            assertEquals(patched.data, stored.data)
            assertEquals(json("""{ "author": "a", "status": "complete" }"""), patched.extras.asJsonObject()["headers"])
            assertEquals(patched.extras.asJsonObject()["headers"], stored.extras.asJsonObject()["headers"])
        } finally {
            pair.close()
        }
    }

    /**
     * @UTS realtime/integration/RTL32/patch-json-text-apply-5
     */
    @ParameterizedTest(name = "useBinaryProtocol={0}")
    @ValueSource(booleans = [false, true])
    fun `RTL32, TM9f5 - patch applied to JSON text matches the stored value`(useBinaryProtocol: Boolean) = runTest {
        val pair = connectedPair("mutable:rt-patch-text-" + UUID.randomUUID(), useBinaryProtocol)
        try {
            // A string, not an object: it is sent, stored and delivered as text
            val text = "{ \"content\" : [ {\"text\":\"Hel\"} ], \"tmp\": 1, \"n\": 1.0 }"
            pair.channelA.awaitPublish(Message("text", text))

            pollUntil(10.seconds, 200.milliseconds) { pair.received.size >= 1 }

            val original = pair.received[0]
            val serial = original.serial

            val patchResult = pair.channelA.awaitPatch(
                Message().apply {
                    this.serial = serial
                    patches = MessagePatches(
                        MessagePatchDataOperation.append("/content/0/text", "lo \"world\""),
                        MessagePatchDataOperation.set("/content/-", "end"),
                        MessagePatchDataOperation.remove("/tmp"),
                        MessagePatchDataOperation.set("/obj", JsonObject().apply { addProperty("spaced", 1) }),
                    )
                },
                null,
            )

            pollUntil(10.seconds, 200.milliseconds) { pair.received.size >= 2 }

            val patched = Message.applyPatch(original, pair.received[1])

            val stored = awaitVersion(pair.channelB, serial, patchResult)

            assertEquals(text, original.data)

            // TM9f5: compared as JSON values, since the formatting of the resulting text is not specified.
            val patchedValue = json(assertIs<String>(patched.data))
            assertEquals(
                json("""{ "content": [{ "text": "Hello \"world\"" }, "end"], "n": 1, "obj": { "spaced": 1 } }"""),
                patchedValue,
            )
            assertTrue(patched.encoding.isNullOrEmpty())

            assertEquals(patchedValue, json(assertIs<String>(stored.data)))
        } finally {
            pair.close()
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private class ConnectedPair(
        val clientA: PubSubRealtimeClient,
        val clientB: PubSubRealtimeClient,
        val channelA: Channel,
        val channelB: Channel,
        val received: MutableList<Message>,
    ) {
        fun close() {
            clientA.close()
            clientB.close()
        }
    }

    /** Two connected clients on [channelName]: B attached and subscribed, then A attached. */
    private suspend fun connectedPair(channelName: String, useBinaryProtocol: Boolean): ConnectedPair {
        val clientA = newClient(useBinaryProtocol)
        val clientB = newClient(useBinaryProtocol)
        clientA.connect()
        clientB.connect()
        awaitState(clientA, ConnectionState.connected, 10.seconds)
        awaitState(clientB, ConnectionState.connected, 10.seconds)

        val channelA = clientA.channels.get(channelName)
        val channelB = clientB.channels.get(channelName)

        channelB.attach()
        awaitChannelState(channelB, ChannelState.attached, 10.seconds)

        val received = CopyOnWriteArrayList<Message>()
        channelB.subscribe { received.add(it) }

        channelA.attach()
        awaitChannelState(channelA, ChannelState.attached, 10.seconds)
        return ConnectedPair(clientA, clientB, channelA, channelB, received)
    }

    private fun newClient(useBinaryProtocol: Boolean): PubSubRealtimeClient = TestRealtimeClient {
        key = app.defaultKey
        endpoint = SandboxApp.sandboxEndpoint
        this.useBinaryProtocol = useBinaryProtocol
        autoConnect = false
    }

    private fun json(text: String): JsonElement = JsonParser.parseString(text)

    /** Polls `getMessage(serial)` until it returns the version that [result] created. */
    private suspend fun awaitVersion(channel: Channel, serial: String, result: UpdateDeleteResult): Message {
        var message: Message? = null
        pollUntil(10.seconds, 500.milliseconds) {
            val msg = runCatching { channel.getMessage(serial) }.getOrNull()
            message = msg
            msg?.version?.serial == result.versionSerial
        }
        return message!!
    }

    private suspend fun Channel.awaitPublish(message: Message): PublishResult =
        suspendCancellableCoroutine { cont ->
            publish(message, callback(cont))
        }

    private suspend fun Channel.awaitPatch(message: Message, operation: MessageOperation?): UpdateDeleteResult =
        suspendCancellableCoroutine { cont ->
            patchMessage(message, operation, callback(cont))
        }

    private fun <T> callback(cont: kotlinx.coroutines.CancellableContinuation<T>) = object : Callback<T> {
        override fun onSuccess(result: T) {
            if (cont.isActive) cont.resume(result)
        }

        override fun onError(reason: ErrorInfo) {
            if (cont.isActive) cont.resumeWithException(AblyException.fromErrorInfo(reason))
        }
    }
}
