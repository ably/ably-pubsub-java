package io.ably.pubsub.uts.integration.standard.rest

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ably.pubsub.http.Channel
import io.ably.pubsub.http.PubSubHttpClient
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.ChannelOptions
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessageAction
import io.ably.pubsub.types.MessageExtras
import io.ably.pubsub.types.MessageOperation
import io.ably.pubsub.types.MessagePatchDataOperation
import io.ably.pubsub.types.MessagePatchExtras
import io.ably.pubsub.types.MessagePatchHeaderOperation
import io.ably.pubsub.types.MessagePatches
import io.ably.pubsub.types.PaginatedResult
import io.ably.pubsub.types.UpdateDeleteResult
import io.ably.pubsub.uts.infra.integration.SandboxApp
import io.ably.pubsub.uts.infra.pollUntil
import io.ably.pubsub.uts.infra.unit.TestHttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Direct-sandbox integration tests of `RestChannel#patchMessage` — ably-java's `Channel.patchMessage` —
 * against the Ably Sandbox. Channel names use the `mutable:` namespace, which the shared test app configures
 * with `mutableMessages: true`.
 *
 * Each test runs once per protocol variant (JSON / msgpack) per the spec's `PROTOCOL` dimension.
 *
 * Source spec: the patch tests of `rest/integration/mutable_messages.md`. Spec points: RSL15, RSL15g,
 * RSL15h, MPD3.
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
     * @UTS rest/integration/RSL15/patch-message-3
     */
    @ParameterizedTest(name = "useBinaryProtocol={0}")
    @ValueSource(booleans = [false, true])
    fun `RSL15 - patchMessage patches values inside JSON data and headers`(useBinaryProtocol: Boolean) = runTest {
        val channel = newClient(useBinaryProtocol).channels.get("mutable:test-RSL15-patch-" + UUID.randomUUID())

        // Publish a message with JSON object data and headers
        val publishResult = channel.publishWithResult(arrayOf(Message().apply {
            name = "patchable"
            data = json("""{ "content": [{ "text": "Hel" }], "status": "draft", "tmp": true }""")
            extras = MessageExtras(json("""{ "headers": { "draft": "true", "author": "a" } }""").asJsonObject)
        }))
        val serial = publishResult.serials[0]!!

        // Patch values inside data, and the headers
        val patchResult = channel.patchMessage(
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

        val patchedMsg = awaitVersion(channel, serial, patchResult)

        assertTrue(patchResult.versionSerial!!.isNotEmpty())

        assertEquals(serial, patchedMsg.serial)
        assertEquals("patchable", patchedMsg.name)
        assertEquals(MessageAction.MESSAGE_UPDATE, patchedMsg.action)
        assertEquals("patched content", patchedMsg.version.description)

        assertEquals(
            json("""{ "content": [{ "text": "Hello" }, { "text": "world" }], "status": "done", "count": 2 }"""),
            patchedMsg.data,
        )
        assertEquals(json("""{ "author": "a", "status": "complete" }"""), patchedMsg.extras.asJsonObject()["headers"])
    }

    /**
     * @UTS rest/integration/RSL15g/patch-values-round-trip-0
     */
    @ParameterizedTest(name = "useBinaryProtocol={0}")
    @ValueSource(booleans = [false, true])
    fun `RSL15g, MPD3 - patch values of every type are applied as sent`(useBinaryProtocol: Boolean) = runTest {
        val channel = newClient(useBinaryProtocol).channels.get("mutable:test-RSL15g-values-" + UUID.randomUUID())

        val publishResult = channel.publishWithResult("values", json("""{ "initial": true }"""))
        val serial = publishResult.serials[0]!!

        val patchResult = channel.patchMessage(Message().apply {
            this.serial = serial
            patches = MessagePatches(
                MessagePatchDataOperation.set("/string", "text"),
                MessagePatchDataOperation.set("/number", 42L),
                MessagePatchDataOperation.set("/boolean", false),
                MessagePatchDataOperation.set("/null", JsonNull.INSTANCE),
                MessagePatchDataOperation.set("/object", JsonObject().apply { addProperty("b", 1) }),
                MessagePatchDataOperation.set("/array", JsonArray().apply { add(1); add("two") }),
            )
        })

        val patchedMsg = awaitVersion(channel, serial, patchResult)

        assertEquals(
            json(
                """
                {
                  "initial": true,
                  "string": "text",
                  "number": 42,
                  "boolean": false,
                  "null": null,
                  "object": { "b": 1 },
                  "array": [1, "two"]
                }
                """,
            ),
            patchedMsg.data,
        )
    }

    /**
     * @UTS rest/integration/RSL15/patch-json-text-4
     */
    @ParameterizedTest(name = "useBinaryProtocol={0}")
    @ValueSource(booleans = [false, true])
    fun `RSL15 - patchMessage patches JSON text held in string data`(useBinaryProtocol: Boolean) = runTest {
        val channel = newClient(useBinaryProtocol).channels.get("mutable:test-RSL15-patch-text-" + UUID.randomUUID())

        // A string, not an object: it is sent and stored as text, with no encoding
        val text = "{ \"content\" : [ {\"text\":\"Hel\"} ], \"tmp\": 1, \"n\": 1.0 }"
        val publishResult = channel.publishWithResult("text", text)
        val serial = publishResult.serials[0]!!

        val patchResult = channel.patchMessage(Message().apply {
            this.serial = serial
            patches = MessagePatches(
                MessagePatchDataOperation.append("/content/0/text", "lo \"world\""),
                MessagePatchDataOperation.set("/content/-", "end"),
                MessagePatchDataOperation.remove("/tmp"),
                MessagePatchDataOperation.set("/obj", JsonObject().apply { addProperty("spaced", 1) }),
            )
        })

        val patchedMsg = awaitVersion(channel, serial, patchResult)

        // TM9f5: the stored text represents the patched value; its formatting is not specified.
        assertEquals(
            json("""{ "content": [{ "text": "Hello \"world\"" }, "end"], "n": 1, "obj": { "spaced": 1 } }"""),
            json(assertIs<String>(patchedMsg.data)),
        )
        assertTrue(patchedMsg.encoding.isNullOrEmpty())
    }

    /**
     * @UTS rest/integration/RSL15h/patch-encrypted-channel-rejected-0
     */
    @ParameterizedTest(name = "useBinaryProtocol={0}")
    @ValueSource(booleans = [false, true])
    fun `RSL15h - patchMessage fails on an encrypted channel, while updateMessage works`(useBinaryProtocol: Boolean) = runTest {
        val channel = newClient(useBinaryProtocol).channels.get(
            "mutable:test-RSL15h-encrypted-" + UUID.randomUUID(),
            ChannelOptions.withCipherKey("WUP6u0K7MXI5Zeo0VppPwg=="),
        )

        val publishResult = channel.publishWithResult("secret", json("""{ "text": "Hel" }"""))
        val serial = publishResult.serials[0]!!

        val patchError = assertFailsWith<AblyException> {
            channel.patchMessage(Message().apply {
                this.serial = serial
                patches = MessagePatches(MessagePatchDataOperation.append("/text", "lo"))
            })
        }.errorInfo

        val updateResult = channel.updateMessage(
            Message().apply {
                this.serial = serial
                data = json("""{ "text": "Hello" }""")
            },
            MessageOperation().apply { description = "updated" },
        )

        val updatedMsg = awaitVersion(channel, serial, updateResult)

        var versions: PaginatedResult<Message>? = null
        pollUntil(10.seconds, 500.milliseconds) {
            val page = channel.getMessageVersions(serial, null)
            versions = page
            page.items().size >= 2
        }

        assertEquals(40000, patchError.code)
        assertEquals(400, patchError.statusCode)

        assertEquals(MessageAction.MESSAGE_UPDATE, updatedMsg.action)
        assertEquals(json("""{ "text": "Hello" }"""), updatedMsg.data)
        assertEquals("updated", updatedMsg.version.description)

        // The original and the update, and no version from the patch
        val items = versions!!.items()
        assertEquals(2, items.size)
        for (item in items) {
            // SDK deviation (TM2s): the SDK does not initialise the version of a message received without
            // one, as the original is, so its version serial is taken to be the message serial (TM2s1) unless
            // RUN_DEVIATIONS is set. See deviations.md.
            val versionSerial =
                if (System.getenv("RUN_DEVIATIONS") != null) item.version.serial else (item.version?.serial ?: item.serial)
            assertTrue(versionSerial in listOf(serial, updateResult.versionSerial), versionSerial)
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun newClient(useBinaryProtocol: Boolean): PubSubHttpClient = TestHttpClient {
        key = app.defaultKey
        endpoint = SandboxApp.sandboxEndpoint
        this.useBinaryProtocol = useBinaryProtocol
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
}
