package io.ably.pubsub.uts.unit.rest

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.ChannelOptions
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessagePatchDataOperation
import io.ably.pubsub.types.MessagePatchExtras
import io.ably.pubsub.types.MessagePatchHeaderOperation
import io.ably.pubsub.types.MessagePatches
import io.ably.pubsub.uts.unit.objects.encodeUriComponent
import io.ably.pubsub.uts.unit.objects.msgpackDecode
import io.ably.pubsub.uts.unit.objects.parseJson
import io.ably.pubsub.uts.unit.objects.randomId
import io.ably.pubsub.uts.unit.objects.respondWithBody
import io.ably.pubsub.uts.unit.objects.setupRestObject
import kotlinx.coroutines.test.runTest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * `RestChannel#patchMessage` — ably-java's `Channel.patchMessage`, which blocks until the request completes.
 * A spec `MessagePatches(data: [...], extras: { "headers": [...] })` is a [MessagePatches] holding a
 * [MessagePatchExtras]; a JSON value given as an operation's data is a `JsonElement`, or a `Number` or
 * `Boolean`, with `JsonNull.INSTANCE` for `null`, and binary is a `ByteArray`.
 *
 * Source spec: `rest/unit/channel/patch_message.md`. Spec points: RSL15, RSL15a, RSL15b, RSL15b1, RSL15e,
 * RSL15g, RSL15h, MPD3, MPD3a, MPD3b, MPD3c, MPD3d, MPD3e.
 */
class PatchMessageTest {

    private fun setup(channelName: String, useBinaryProtocol: Boolean = false) =
        setupRestObject(channelName, useBinaryProtocol) { req ->
            req.respondWithBody(200, mapOf("versionSerial" to "vs1"), useBinaryProtocol)
        }

    private fun patchMessage(serial: String?, patches: MessagePatches) = Message().apply {
        this.serial = serial
        this.patches = patches
    }

    private fun base64(text: String): ByteArray = Base64.getDecoder().decode(text)

    /**
     * The operation that the wire JSON [op] decodes to. The public API cannot build an operation that MPD3b
     * rejects, such as binary with a path or another encoding, but a received operation can be one.
     */
    private fun receivedOperation(op: String): MessagePatchDataOperation =
        Message.fromEncoded(JsonParser.parseString("""{ "patches": { "data": [$op] } }""").asJsonObject, null)
            .patches.data[0]

    private fun Any?.asMap(): Map<*, *> = assertIs<Map<*, *>>(this)

    private fun Any?.asList(): List<*> = assertIs<List<*>>(this)

    /**
     * @UTS rest/unit/RSL15b1/patch-sends-patch-action-0
     */
    @Test
    fun `RSL15b, RSL15b1 - patchMessage sends PATCH with action MESSAGE_PATCH`() = runTest {
        val channelName = "test-RSL15-patch-${randomId()}"
        val setup = setup(channelName)

        val result = setup.channel.patchMessage(
            patchMessage(
                "msg-serial-1",
                MessagePatches(
                    arrayOf(MessagePatchDataOperation.append("/content/0/text", " more text")),
                    MessagePatchExtras(
                        MessagePatchHeaderOperation.set("status", "complete"),
                        MessagePatchHeaderOperation.remove("draft"),
                    ),
                ),
            ),
        )

        assertEquals(1, setup.capturedRequests.size)
        val request = setup.capturedRequests[0]
        assertEquals("PATCH", request.method)
        assertEquals("/channels/" + encodeUriComponent(channelName) + "/messages/msg-serial-1", request.url.path)

        val body = parseJson(request.body).asMap()
        assertEquals(6L, body["action"])
        assertEquals("msg-serial-1", body["serial"])
        val patches = body["patches"].asMap()
        assertEquals(
            listOf(mapOf("op" to "append", "path" to "/content/0/text", "data" to " more text")),
            patches["data"],
        )
        assertEquals(
            listOf(
                mapOf("op" to "set", "key" to "status", "value" to "complete"),
                mapOf("op" to "remove", "key" to "draft"),
            ),
            patches["extras"].asMap()["headers"],
        )

        assertEquals("vs1", result.versionSerial)
    }

    /**
     * @UTS rest/unit/RSL15g/patch-values-encoded-json-0
     */
    @Test
    fun `RSL15g, MPD3 - patch operation values encoded with the JSON protocol`() = runTest {
        val setup = setup("test-RSL15g-json-${randomId()}")

        setup.channel.patchMessage(
            patchMessage(
                "s1",
                MessagePatches(
                    MessagePatchDataOperation.append("/text", "lo"),
                    MessagePatchDataOperation.set("/obj", JsonObject().apply { addProperty("b", 1) }),
                    MessagePatchDataOperation.set("/list/-", JsonArray().apply { add(1); add(2) }),
                    MessagePatchDataOperation.set("/count", 42L),
                    MessagePatchDataOperation.set("/done", true),
                    MessagePatchDataOperation.set("/cleared", JsonNull.INSTANCE),
                    MessagePatchDataOperation.remove("/old"),
                    MessagePatchDataOperation.append(base64("AQI=")),
                ),
            ),
        )

        val ops = parseJson(setup.capturedRequests[0].body).asMap()["patches"].asMap()["data"].asList()
        assertEquals(8, ops.size)

        // MPD3a — string unchanged
        assertEquals(mapOf("op" to "append", "path" to "/text", "data" to "lo"), ops[0])

        // MPD3c — every other JSON value as JSON text
        val obj = ops[1].asMap()
        assertIs<String>(obj["data"])
        assertEquals(mapOf("b" to 1L), parseJson(obj["data"] as String))
        assertEquals("json", obj["encoding"])
        assertEquals(listOf(1L, 2L), parseJson(ops[2].asMap()["data"] as String))
        assertEquals("json", ops[2].asMap()["encoding"])
        assertEquals("42", ops[3].asMap()["data"])
        assertEquals("json", ops[3].asMap()["encoding"])
        assertEquals("true", ops[4].asMap()["data"])
        assertEquals("json", ops[4].asMap()["encoding"])
        assertEquals("null", ops[5].asMap()["data"])
        assertEquals("json", ops[5].asMap()["encoding"])

        // MPD3d — no data, no encoding
        assertEquals(mapOf("op" to "remove", "path" to "/old"), ops[6])

        // MPD3e — binary as Base64
        assertEquals(mapOf("op" to "append", "data" to "AQI=", "encoding" to "base64"), ops[7])
    }

    /**
     * @UTS rest/unit/RSL15g/patch-values-encoded-msgpack-1
     */
    @Test
    fun `RSL15g, MPD3 - patch operation values encoded with the MessagePack protocol`() = runTest {
        val setup = setup("test-RSL15g-msgpack-${randomId()}", useBinaryProtocol = true)

        setup.channel.patchMessage(
            patchMessage(
                "s1",
                MessagePatches(
                    MessagePatchDataOperation.append("/text", "lo"),
                    MessagePatchDataOperation.set("/count", 42L),
                    MessagePatchDataOperation.append(base64("AQI=")),
                ),
            ),
        )

        val body = msgpackDecode(setup.capturedRequests[0].body).asMap()
        assertEquals(6L, body["action"])
        val ops = body["patches"].asMap()["data"].asList()

        assertEquals("lo", ops[0].asMap()["data"])
        assertNull(ops[0].asMap()["encoding"])

        // JSON value as a MessagePack string
        assertIs<String>(ops[1].asMap()["data"])
        assertEquals("42", ops[1].asMap()["data"])
        assertEquals("json", ops[1].asMap()["encoding"])

        // binary as MessagePack binary
        assertContentEquals(base64("AQI="), assertIs<ByteArray>(ops[2].asMap()["data"]))
        assertNull(ops[2].asMap()["encoding"])
    }

    /**
     * @UTS rest/unit/MPD3b/patch-values-rejected-0
     */
    @Test
    fun `MPD3b - patchMessage fails on binary with a path, or an unsupported encoding`() = runTest {
        val setup = setup("test-MPD3b-${randomId()}")

        // ably-java builds an operation with an encoding only by decoding one. A received utf-8 encoding is
        // decoded (MPD4), so the spec's utf-8 is replaced by an encoding that cannot be decoded.
        for (op in listOf(
            receivedOperation("""{ "op": "append", "path": "/bin", "data": "AQI=", "encoding": "base64" }"""),
            receivedOperation("""{ "op": "set", "data": "AQI=", "encoding": "json/base64" }"""),
            receivedOperation("""{ "op": "set", "path": "/a", "data": "x", "encoding": "custom" }"""),
        )) {
            val error = assertFailsWith<AblyException>(op.toString()) {
                setup.channel.patchMessage(patchMessage("s1", MessagePatches(op)))
            }.errorInfo
            assertEquals(40039, error.code, op.toString())
            assertEquals(400, error.statusCode)
        }

        assertEquals(0, setup.capturedRequests.size)
    }

    /**
     * @UTS rest/unit/RSL15h/patch-encrypted-channel-rejected-0
     */
    @Test
    fun `RSL15h - patchMessage fails on a channel with a cipher`() = runTest {
        val setup = setup("unused")
        val channel = setup.client.channels.get(
            "test-RSL15h-${randomId()}",
            ChannelOptions.withCipherKey("WUP6u0K7MXI5Zeo0VppPwg=="),
        )

        val error = assertFailsWith<AblyException> {
            channel.patchMessage(
                patchMessage("s1", MessagePatches(MessagePatchDataOperation.append("/text", "x"))),
            )
        }.errorInfo
        assertEquals(40000, error.code)
        assertEquals(400, error.statusCode)
        assertEquals(0, setup.capturedRequests.size)

        // Other operations are still sent on an encrypted channel
        channel.updateMessage(Message().apply {
            serial = "s1"
            data = "updated"
        })
        assertEquals(1, setup.capturedRequests.size)
    }

    /**
     * Not from the UTS spec: a cipher set by a later `channels.get(name, options)` on an existing channel is
     * checked as well (RSL15h).
     */
    @Test
    fun `RSL15h - patchMessage fails on a channel given a cipher after it was created`() = runTest {
        val setup = setup("unused")
        val channelName = "test-RSL15h-${randomId()}"
        setup.client.channels.get(channelName)
        val channel = setup.client.channels.get(channelName, ChannelOptions.withCipherKey("WUP6u0K7MXI5Zeo0VppPwg=="))

        val error = assertFailsWith<AblyException> {
            channel.patchMessage(
                patchMessage("s1", MessagePatches(MessagePatchDataOperation.append("/text", "x"))),
            )
        }.errorInfo
        assertEquals(40000, error.code)
        assertEquals(0, setup.capturedRequests.size)
    }

    /**
     * @UTS rest/unit/RSL15a/patch-serial-required-0
     */
    @Test
    fun `RSL15a - patchMessage requires a serial`() = runTest {
        val setup = setup("test-RSL15a-patch-${randomId()}")

        val error = assertFailsWith<AblyException> {
            setup.channel.patchMessage(
                patchMessage(null, MessagePatches(MessagePatchDataOperation.append("/text", "x"))),
            )
        }.errorInfo
        assertEquals(40003, error.code)

        assertEquals(0, setup.capturedRequests.size)
    }
}
