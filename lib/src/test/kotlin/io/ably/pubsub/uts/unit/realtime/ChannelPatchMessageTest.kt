package io.ably.pubsub.uts.unit.realtime

import com.google.gson.JsonPrimitive
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ably.pubsub.realtime.Channel
import io.ably.pubsub.realtime.ChannelState
import io.ably.pubsub.realtime.ConnectionState
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.Callback
import io.ably.pubsub.types.ChannelOptions
import io.ably.pubsub.types.ErrorInfo
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessageAction
import io.ably.pubsub.types.MessagePatchDataOperation
import io.ably.pubsub.types.MessagePatchExtras
import io.ably.pubsub.types.MessagePatchHeaderOperation
import io.ably.pubsub.types.MessagePatches
import io.ably.pubsub.types.ProtocolMessage
import io.ably.pubsub.types.PublishResult
import io.ably.pubsub.types.UpdateDeleteResult
import io.ably.pubsub.util.Serialisation
import io.ably.pubsub.uts.infra.awaitChannelState
import io.ably.pubsub.uts.infra.awaitState
import io.ably.pubsub.uts.infra.pollUntil
import io.ably.pubsub.uts.infra.unit.CONNECTED_MESSAGE
import io.ably.pubsub.uts.infra.unit.MockWebSocket
import io.ably.pubsub.uts.infra.unit.TestRealtimeClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `RealtimeChannel#patchMessage` — ably-java's `Channel.patchMessage`, which reports its result to a
 * [Callback]; the spec's `AWAIT channel.patchMessage(...)` waits for it. A wire message injected by the mock
 * server is built from its JSON, as the SDK would decode it.
 *
 * Source spec: `realtime/unit/channels/channel_patch_message.md`. Spec points: RTL32, RTL32b, RTL32b1,
 * RTL32d, RTL32f, RTL32g, MPD3, MPD3e, MPD4, TM2v, TM9.
 */
class ChannelPatchMessageTest {

    /** A mock server that ACKs each MESSAGE with the version serial `version-serial-1`. */
    private fun ackingMock(captured: MutableList<ProtocolMessage>): MockWebSocket {
        lateinit var mockWs: MockWebSocket
        mockWs = MockWebSocket {
            onConnectionAttempt = { conn -> conn.respondWithSuccess(CONNECTED_MESSAGE) }
            onMessageFromClient = { msg ->
                captured.add(msg)
                if (msg.action == ProtocolMessage.Action.message) {
                    mockWs.sendToClient(ProtocolMessage(ProtocolMessage.Action.ack).apply {
                        msgSerial = msg.msgSerial
                        count = 1
                        res = arrayOf(PublishResult(arrayOf("version-serial-1")))
                    })
                }
            }
        }
        return mockWs
    }

    /** A mock server that answers ATTACH with ATTACHED. */
    private fun attachingMock(): MockWebSocket {
        lateinit var mockWs: MockWebSocket
        mockWs = MockWebSocket {
            onConnectionAttempt = { conn -> conn.respondWithSuccess(CONNECTED_MESSAGE) }
            onMessageFromClient = { msg ->
                if (msg.action == ProtocolMessage.Action.attach) {
                    mockWs.sendToClient(ProtocolMessage(ProtocolMessage.Action.attached, msg.channel))
                }
            }
        }
        return mockWs
    }

    private suspend fun Channel.awaitPatch(message: Message): UpdateDeleteResult {
        val result = CompletableDeferred<UpdateDeleteResult>()
        patchMessage(message, object : Callback<UpdateDeleteResult> {
            override fun onSuccess(r: UpdateDeleteResult) {
                result.complete(r)
            }

            override fun onError(reason: ErrorInfo) {
                result.completeExceptionally(AblyException.fromErrorInfo(reason))
            }
        })
        return result.await()
    }

    private fun patchMessage(serial: String, patches: MessagePatches) = Message().apply {
        this.serial = serial
        this.patches = patches
    }

    /** A MESSAGE ProtocolMessage for [channelName] holding [wireMessages], a JSON array, as the server sends it. */
    private fun messageFromServer(channelName: String, id: String, timestamp: Long, wireMessages: String): ProtocolMessage {
        val json = JsonObject().apply {
            addProperty("action", ProtocolMessage.Action.message.ordinal)
            addProperty("channel", channelName)
            addProperty("id", id)
            addProperty("timestamp", timestamp)
            add("messages", JsonParser.parseString(wireMessages))
        }
        return Serialisation.gson.fromJson(json, ProtocolMessage::class.java)
    }

    private fun Message.toJson(): JsonObject = Serialisation.gson.toJsonTree(this).asJsonObject

    private fun json(text: String): JsonElement = JsonParser.parseString(text)

    /**
     * @UTS realtime/unit/RTL32b1/patch-message-action-0
     */
    @Test
    fun `RTL32b, RTL32b1, RTL32d - patchMessage sends MESSAGE ProtocolMessage with action MESSAGE_PATCH`() = runTest {
        val channelName = "test-RTL32-patch-${UUID.randomUUID()}"
        val captured = CopyOnWriteArrayList<ProtocolMessage>()
        val client = TestRealtimeClient {
            autoConnect = false
            install(ackingMock(captured))
        }
        val channel = client.channels.get(channelName)

        try {
            client.connect()
            awaitState(client, ConnectionState.connected)

            val result = channel.awaitPatch(
                patchMessage(
                    "msg-serial-1",
                    MessagePatches(
                        arrayOf(MessagePatchDataOperation.append("/text", "lo")),
                        MessagePatchExtras(MessagePatchHeaderOperation.set("status", "complete")),
                    ),
                ),
            )

            val messagePm = assertNotNull(captured.lastOrNull { it.action == ProtocolMessage.Action.message })
            assertEquals(channelName, messagePm.channel)
            assertEquals(1, messagePm.messages.size)

            val msg = messagePm.messages[0].toJson()
            assertEquals(6, msg["action"].asInt)
            assertEquals("msg-serial-1", msg["serial"].asString)
            val patches = msg["patches"].asJsonObject
            assertEquals(json("""[{ "op": "append", "path": "/text", "data": "lo" }]"""), patches["data"])
            assertEquals(
                json("""[{ "op": "set", "key": "status", "value": "complete" }]"""),
                patches["extras"].asJsonObject["headers"],
            )

            assertEquals("version-serial-1", result.versionSerial)

            // The patch was sent without attaching the channel
            assertTrue(captured.none { it.action == ProtocolMessage.Action.attach })
            assertEquals(ChannelState.initialized, channel.state)
        } finally {
            client.close()
        }
    }

    /**
     * @UTS realtime/unit/RTL32f/patch-values-encoded-0
     */
    @Test
    fun `RTL32f, MPD3c, MPD3e - patch operation values encoded per MPD3`() = runTest {
        val captured = CopyOnWriteArrayList<ProtocolMessage>()
        val client = TestRealtimeClient {
            autoConnect = false
            install(ackingMock(captured))
        }
        val channel = client.channels.get("test-RTL32f-${UUID.randomUUID()}")

        try {
            client.connect()
            awaitState(client, ConnectionState.connected)

            channel.awaitPatch(
                patchMessage(
                    "s1",
                    MessagePatches(
                        MessagePatchDataOperation.set("/obj", JsonObject().apply { addProperty("b", 1) }),
                        MessagePatchDataOperation.set("/name", "text"),
                        MessagePatchDataOperation.set("/done", true),
                        MessagePatchDataOperation.append(java.util.Base64.getDecoder().decode("AQI=")),
                    ),
                ),
            )

            val messagePm = assertNotNull(captured.lastOrNull { it.action == ProtocolMessage.Action.message })
            val ops = messagePm.messages[0].toJson()["patches"].asJsonObject["data"].asJsonArray
            assertEquals(json("""{ "b": 1 }"""), json(ops[0].asJsonObject["data"].asString))
            assertEquals("json", ops[0].asJsonObject["encoding"].asString)
            assertEquals(json("""{ "op": "set", "path": "/name", "data": "text" }"""), ops[1])
            assertEquals("true", ops[2].asJsonObject["data"].asString)
            assertEquals("json", ops[2].asJsonObject["encoding"].asString)
            // MPD3e — binary as Base64
            assertEquals(json("""{ "op": "append", "data": "AQI=", "encoding": "base64" }"""), ops[3])
        } finally {
            client.close()
        }
    }

    /**
     * @UTS realtime/unit/RTL32g/patch-encrypted-channel-rejected-0
     */
    @Test
    fun `RTL32g - patchMessage fails on a channel with a cipher`() = runTest {
        val captured = CopyOnWriteArrayList<ProtocolMessage>()
        lateinit var mockWs: MockWebSocket
        mockWs = MockWebSocket {
            onConnectionAttempt = { conn -> conn.respondWithSuccess(CONNECTED_MESSAGE) }
            onMessageFromClient = { msg -> captured.add(msg) }
        }
        val client = TestRealtimeClient {
            autoConnect = false
            install(mockWs)
        }
        val channel = client.channels.get(
            "test-RTL32g-${UUID.randomUUID()}",
            ChannelOptions.withCipherKey("WUP6u0K7MXI5Zeo0VppPwg=="),
        )

        try {
            client.connect()
            awaitState(client, ConnectionState.connected)

            val error = runCatching {
                channel.awaitPatch(patchMessage("s1", MessagePatches(MessagePatchDataOperation.append("/text", "x"))))
            }.exceptionOrNull()
            val errorInfo = (error as AblyException).errorInfo
            assertEquals(40000, errorInfo.code)
            assertEquals(400, errorInfo.statusCode)

            assertTrue(captured.none { it.action == ProtocolMessage.Action.message })
        } finally {
            client.close()
        }
    }

    /**
     * @UTS realtime/unit/MPD4/patch-received-decoded-0
     */
    @Test
    fun `MPD4, TM2v - received MESSAGE_PATCH is decoded and delivered to subscribers`() = runTest {
        val channelName = "test-MPD4-${UUID.randomUUID()}"
        val mockWs = attachingMock()
        val client = TestRealtimeClient {
            autoConnect = false
            install(mockWs)
        }
        val channel = client.channels.get(channelName)
        val received = CopyOnWriteArrayList<Message>()

        try {
            client.connect()
            awaitState(client, ConnectionState.connected)
            channel.subscribe { received.add(it) }
            awaitChannelState(channel, ChannelState.attached)

            mockWs.sendToClient(
                messageFromServer(
                    channelName, "conn:0", 1700000002000,
                    """
                    [{
                      "action": 6,
                      "serial": "msg-serial-1",
                      "version": { "serial": "version-serial-2", "timestamp": 1700000002000 },
                      "patches": {
                        "data": [
                          { "op": "set", "path": "/a", "data": "{\"b\":1}", "encoding": "json" },
                          { "op": "set", "path": "/c", "data": "plain" },
                          { "op": "append", "path": "/d", "data": "text" }
                        ],
                        "extras": { "headers": [{ "op": "set", "key": "status", "value": "complete" }] }
                      }
                    }]
                    """,
                ),
            )
            pollUntil { received.size == 1 }

            val msg = received[0]
            assertEquals(MessageAction.MESSAGE_PATCH, msg.action)
            assertEquals("msg-serial-1", msg.serial)
            assertEquals("version-serial-2", msg.version.serial)

            val ops = msg.patches.data
            assertEquals(3, ops.size)

            // MPD4 — JSON value is decoded
            assertEquals("set", ops[0].op)
            assertEquals("/a", ops[0].path)
            assertEquals(JsonParser.parseString("""{ "b": 1 }"""), ops[0].jsonData)
            assertTrue(ops[0].encoding.isNullOrEmpty())

            // MPD4 — a string without an encoding is left as it is
            assertEquals("plain", ops[1].stringData)
            assertTrue(ops[1].encoding.isNullOrEmpty())

            assertEquals("text", ops[2].stringData)
            assertTrue(ops[2].encoding.isNullOrEmpty())

            val header = msg.patches.extras.headers[0]
            assertEquals("set", header.op)
            assertEquals("status", header.key)
            assertEquals(JsonPrimitive("complete"), header.value)
        } finally {
            client.close()
        }
    }

    /**
     * @UTS realtime/unit/TM9/subscriber-applies-patch-0
     */
    @Test
    fun `TM9 - subscriber keeps its message up to date with Message applyPatch`() = runTest {
        val channelName = "test-TM9-subscriber-${UUID.randomUUID()}"
        val mockWs = attachingMock()
        val client = TestRealtimeClient {
            autoConnect = false
            install(mockWs)
        }
        val channel = client.channels.get(channelName)
        val patchedMessage = AtomicReference<Message>()
        val patchesApplied = AtomicInteger()

        try {
            client.connect()
            awaitState(client, ConnectionState.connected)
            channel.subscribe { msg ->
                if (msg.action == MessageAction.MESSAGE_CREATE) {
                    patchedMessage.set(msg)
                } else if (msg.action == MessageAction.MESSAGE_PATCH) {
                    patchedMessage.set(Message.applyPatch(patchedMessage.get(), msg))
                    patchesApplied.incrementAndGet()
                }
            }
            awaitChannelState(channel, ChannelState.attached)

            fun sendMessage(msgSerial: String, wireMessage: String) =
                mockWs.sendToClient(messageFromServer(channelName, "conn:$msgSerial", 1700000000000, "[$wireMessage]"))

            sendMessage(
                "0",
                """
                {
                  "action": 0,
                  "serial": "msg-serial-1",
                  "clientId": "author",
                  "name": "reply",
                  "data": "{\"text\":\"Hel\",\"toolCalls\":[]}",
                  "encoding": "json"
                }
                """,
            )
            sendMessage(
                "1",
                """
                {
                  "action": 6,
                  "serial": "msg-serial-1",
                  "clientId": "patcher",
                  "version": { "serial": "version-serial-2", "timestamp": 1700000001000 },
                  "patches": { "data": [{ "op": "append", "path": "/text", "data": "lo" }] }
                }
                """,
            )
            sendMessage(
                "2",
                """
                {
                  "action": 6,
                  "serial": "msg-serial-1",
                  "version": { "serial": "version-serial-3", "timestamp": 1700000002000 },
                  "patches": {
                    "data": [{ "op": "set", "path": "/toolCalls/-", "data": "{\"name\":\"search\"}", "encoding": "json" }],
                    "extras": { "headers": [{ "op": "set", "key": "status", "value": "complete" }] }
                  }
                }
                """,
            )
            pollUntil { patchesApplied.get() == 2 }

            val patched = patchedMessage.get()
            assertEquals(MessageAction.MESSAGE_UPDATE, patched.action)
            assertEquals("msg-serial-1", patched.serial)
            assertEquals("version-serial-3", patched.version.serial)
            assertEquals(json("""{ "text": "Hello", "toolCalls": [{ "name": "search" }] }"""), patched.data)
            assertEquals(json("""{ "status": "complete" }"""), patched.extras.asJsonObject()["headers"])

            // Kept from the MESSAGE_CREATE, not taken from the patches
            assertEquals("author", patched.clientId)
            assertEquals("reply", patched.name)
        } finally {
            client.close()
        }
    }
}
