package io.ably.pubsub.uts.unit.types

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessageAction
import io.ably.pubsub.util.Serialisation
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `Message.applyPatch` — ably-java's static [Message.applyPatch]. The spec's helpers `decode` and
 * `decode_patch` build messages with [Message.fromEncoded] from wire JSON, so decoded JSON data is a
 * [JsonElement], JSON text is a `String` and binary data is a `ByteArray`. JSON is compared as parsed
 * `JsonElement`s.
 *
 * Source spec: `rest/unit/types/message_apply_patch.md`. Spec points: TM9, TM9a-TM9g4.
 */
class MessageApplyPatchTest {

    /** The spec's `decode(values)`: a message with serial `s1` and timestamp 1, plus [values] (JSON members). */
    private fun decode(values: String = ""): Message {
        val json = JsonObject().apply {
            addProperty("serial", "s1")
            addProperty("timestamp", 1)
        }
        if (values.isNotBlank()) {
            for ((key, value) in JsonParser.parseString("{$values}").asJsonObject.entrySet()) json.add(key, value)
        }
        return Message.fromEncoded(json, null)
    }

    /** The spec's `decode_patch(patches, values)`: a MESSAGE_PATCH with version `v2`. */
    private fun decodePatch(patches: String, values: String = ""): Message =
        decode(
            """"action": 6, "version": { "serial": "v2", "timestamp": 2 }, "patches": $patches""" +
                if (values.isBlank()) "" else ", $values",
        )

    private fun json(text: String): JsonElement = JsonParser.parseString(text)

    private fun base64(text: String): ByteArray = Base64.getDecoder().decode(text)

    /** A patch, TM9a or TM9b, that is not for the message. */
    private fun assertFailsWith40000(block: () -> Unit) {
        val error = assertFailsWith<AblyException> { block() }.errorInfo
        assertEquals(40000, error.code)
        assertEquals(400, error.statusCode)
    }

    /** An operation that cannot be applied (TM9e). */
    private fun assertFailsWith40038(block: () -> Unit) {
        val error = assertFailsWith<AblyException> { block() }.errorInfo
        assertEquals(40038, error.code)
        assertEquals(400, error.statusCode)
    }

    /**
     * @UTS rest/unit/TM9f3/apply-to-decoded-data-0
     */
    @Test
    fun `TM9d, TM9f3, TM9g1 - applies operations to decoded JSON data`() {
        val message = decode(
            """
            "name": "reply",
            "data": "{\"content\":[{\"type\":\"text\",\"text\":\"Hel\"}],\"meta\":{\"kept\":true}}",
            "encoding": "json",
            "extras": { "headers": { "status": "streaming", "model": "m1" } }
            """,
        )
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "append", "path": "/content/0/text", "data": "lo" },
                { "op": "set", "path": "/content/-", "data": "{\"type\":\"tool\"}", "encoding": "json" },
                { "op": "set", "path": "/done", "data": "true", "encoding": "json" }
              ],
              "extras": {
                "headers": [
                  { "op": "set", "key": "status", "value": "complete" },
                  { "op": "remove", "key": "model" }
                ]
              }
            }
            """,
        )

        val patched = Message.applyPatch(message, patch)

        assertEquals(MessageAction.MESSAGE_UPDATE, patched.action)
        assertEquals("s1", patched.serial)
        assertEquals("reply", patched.name)
        assertEquals("v2", patched.version.serial)
        assertEquals(
            json("""{ "content": [{ "type": "text", "text": "Hello" }, { "type": "tool" }], "meta": { "kept": true }, "done": true }"""),
            patched.data,
        )
        assertTrue(patched.encoding.isNullOrEmpty())
        assertEquals(json("""{ "headers": { "status": "complete" } }"""), patched.extras.asJsonObject())
        assertNull(patched.patches)
    }

    /**
     * @UTS rest/unit/TM9d/keeps-message-fields-0
     */
    @Test
    fun `TM9d - keeps the message's fields other than data, extras and version`() {
        val message = decode(""""clientId": "author", "connectionId": "c1", "data": "Hel"""")
        val patch = decodePatch(
            """{ "data": [{ "op": "append", "data": "lo" }] }""",
            """"clientId": "patcher", "connectionId": "c2", "timestamp": 2""",
        )

        val patched = Message.applyPatch(message, patch)

        assertEquals("author", patched.clientId)
        assertEquals("c1", patched.connectionId)
        assertEquals(1L, patched.timestamp)
        assertEquals("v2", patched.version.serial)
        assertEquals("Hello", patched.data)
    }

    /**
     * @UTS rest/unit/TM9c/message-not-mutated-0
     */
    @Test
    fun `TM9c - does not mutate the message`() {
        val message = decode(
            """
            "action": 0,
            "data": "{\"a\":{\"text\":\"x\"},\"b\":{\"unchanged\":true},\"list\":[1]}",
            "encoding": "json",
            "extras": { "headers": { "h": "v" } }
            """,
        )
        val before = Serialisation.gson.toJson(message)
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "append", "path": "/a/text", "data": "y" },
                { "op": "set", "path": "/list/-", "data": "2", "encoding": "json" }
              ],
              "extras": { "headers": [{ "op": "set", "key": "h", "value": "w" }] }
            }
            """,
        )

        val patched = Message.applyPatch(message, patch)

        assertEquals(before, Serialisation.gson.toJson(message))
        assertEquals(MessageAction.MESSAGE_CREATE, message.action)
        assertEquals(json("""{ "a": { "text": "x" }, "b": { "unchanged": true }, "list": [1] }"""), message.data)
        assertEquals(json("""{ "headers": { "h": "v" } }"""), message.extras.asJsonObject())

        assertEquals(json("""{ "a": { "text": "xy" }, "b": { "unchanged": true }, "list": [1, 2] }"""), patched.data)
        assertEquals(json("""{ "headers": { "h": "w" } }"""), patched.extras.asJsonObject())
    }

    /**
     * @UTS rest/unit/TM9f5/apply-to-json-text-0
     */
    @Test
    fun `TM9f5, TM9f3d, TM9f3e, TM9f3f, TM9f3h - applies operations to JSON text`() {
        val text = "{ \"content\" : [ {\"text\":\"Hel\"} ], \"n\": 1.0 }"
        val message = Message.fromEncoded(JsonObject().apply {
            addProperty("serial", "s1")
            addProperty("timestamp", 1)
            addProperty("data", text)
        }, null)
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "append", "path": "/content/0/text", "data": "lo \"world\"" },
                { "op": "set", "path": "/obj", "data": "{ \"spaced\" : 1 }", "encoding": "json" },
                { "op": "set", "path": "/content/-", "data": "end" }
              ]
            }
            """,
        )

        val patched = Message.applyPatch(message, patch)

        val data = assertIs<String>(patched.data)
        val expected = JsonObject().apply {
            add("content", com.google.gson.JsonArray().apply {
                add(JsonObject().apply { addProperty("text", "Hello \"world\"") })
                add("end")
            })
            addProperty("n", 1)
            add("obj", json("""{ "spaced": 1 }"""))
        }
        assertEquals(expected, json(data))
        assertTrue(patched.encoding.isNullOrEmpty())
    }

    /**
     * @UTS rest/unit/TM9f3/path-on-binary-rejected-0
     */
    @Test
    fun `TM9f3 - a path operation on binary data cannot be applied`() {
        val text = "{ \"content\" : [ {\"text\":\"Hel\"} ] }"
        val base64 = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val message = decode(""""data": "$base64", "encoding": "base64"""")
        val patch = decodePatch("""{ "data": [{ "op": "append", "path": "/content/0/text", "data": "lo" }] }""")

        assertFailsWith40038 { Message.applyPatch(message, patch) }
    }

    /**
     * @UTS rest/unit/TM9f5/remove-from-json-text-0
     */
    @Test
    fun `TM9f5, TM9f3g - removes members and elements from JSON text`() {
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "remove", "path": "/a/1" },
                { "op": "remove", "path": "/b" },
                { "op": "remove", "path": "/c" },
                { "op": "remove", "path": "/d/only" }
              ]
            }
            """,
        )
        val message = Message().apply {
            serial = "s1"
            data = "{\"a\":[1,2,3],\"b\":2,\"c\":3,\"d\":{\"only\":true}}"
        }

        val patched = Message.applyPatch(message, patch)

        assertEquals(json("""{ "a": [1, 3], "d": {} }"""), json(assertIs<String>(patched.data)))

        // Last of several
        val message2 = Message().apply {
            serial = "s1"
            data = "{\"a\":1, \"b\":2}"
        }
        val patch2 = decodePatch("""{ "data": [{ "op": "remove", "path": "/b" }] }""")

        val patched2 = Message.applyPatch(message2, patch2)

        assertEquals(json("""{ "a": 1 }"""), json(assertIs<String>(patched2.data)))
    }

    /**
     * @UTS rest/unit/TM9f5/escaped-member-name-0
     */
    @Test
    fun `TM9f5, TM9f3a - escaped member names are matched by their value`() {
        val message = decode(""""data": "{\"a\\u0062\":\"x\",\"c/d\":\"y\"}"""")
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "append", "path": "/ab", "data": "1" },
                { "op": "append", "path": "/c~1d", "data": "2" }
              ]
            }
            """,
        )

        val patched = Message.applyPatch(message, patch)

        assertEquals(json("""{ "ab": "x1", "c/d": "y2" }"""), json(assertIs<String>(patched.data)))
    }

    /**
     * @UTS rest/unit/TM9f5/json-string-escaping-0
     */
    @Test
    fun `TM9f5, TM9f5d - strings written into JSON text are escaped`() {
        val message = decode(""""data": "{\"t\":\"\"}"""")
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "append", "path": "/t", "data": "q\"b\\n\nt\tc\u0001\u001f/é<>&" },
                { "op": "set", "path": "/new\nkey", "data": "v" }
              ]
            }
            """,
        )

        val patched = Message.applyPatch(message, patch)

        val data = assertIs<String>(patched.data)
        val expected = JsonObject().apply {
            addProperty("t", "q\"b\\n\nt\tc\u0001\u001f/é<>&")
            addProperty("new\nkey", "v")
        }
        assertEquals(expected, json(data))
    }

    /**
     * @UTS rest/unit/TM9f2/apply-to-whole-data-0
     */
    @Test
    fun `TM9f2 - applies operations to the whole of data`() {
        val append = decodePatch("""{ "data": [{ "op": "append", "data": " world" }] }""")

        // TM9f2c — string
        assertEquals("hello world", Message.applyPatch(decode(""""data": "hello""""), append).data)

        // TM9f2b — absent data
        var appended = Message.applyPatch(decode(), append)
        assertEquals(" world", appended.data)
        assertTrue(appended.encoding.isNullOrEmpty())

        val appendBinary = decodePatch("""{ "data": [{ "op": "append", "data": "Aw==", "encoding": "base64" }] }""")

        // TM9f2c — binary
        appended = Message.applyPatch(decode(""""data": "AQI=", "encoding": "base64""""), appendBinary)
        assertContentEquals(base64("AQID"), assertIs<ByteArray>(appended.data))
        assertTrue(appended.encoding.isNullOrEmpty())

        // TM9f2b — absent data, binary
        appended = Message.applyPatch(decode(), appendBinary)
        assertContentEquals(base64("Aw=="), assertIs<ByteArray>(appended.data))
        assertTrue(appended.encoding.isNullOrEmpty())

        // TM9f2a — set to a JSON value
        val set = decodePatch("""{ "data": [{ "op": "set", "data": "{\"a\":1}", "encoding": "json" }] }""")
        var patched = Message.applyPatch(decode(""""data": "hello""""), set)
        assertEquals(json("""{ "a": 1 }"""), patched.data)
        assertTrue(patched.encoding.isNullOrEmpty())

        // TM9f2a — set to a string
        val setString = decodePatch("""{ "data": [{ "op": "set", "data": "replaced" }] }""")
        assertEquals(
            "replaced",
            Message.applyPatch(decode(""""data": "{\"a\":1}", "encoding": "json""""), setString).data,
        )

        // TM9f2a — set to a JSON scalar. JSON null is no data, a string is a String, and any other value is the
        // JsonElement that a message's data with the encoding json decodes to.
        for ((text, value) in listOf<Pair<String, Any?>>(
            "null" to null,
            "1" to com.google.gson.JsonPrimitive(1),
            "true" to com.google.gson.JsonPrimitive(true),
            "\"s\"" to "s",
        )) {
            val setScalar = decodePatch(setJson(text))
            val scalar = Message.applyPatch(decode(""""data": "hello""""), setScalar)
            assertEquals(value, scalar.data, text)
            assertTrue(scalar.encoding.isNullOrEmpty())
        }

        // TM9f2a — set to binary
        val setBinary = decodePatch("""{ "data": [{ "op": "set", "data": "AQI=", "encoding": "base64" }] }""")
        patched = Message.applyPatch(decode(""""data": "hello""""), setBinary)
        assertContentEquals(base64("AQI="), assertIs<ByteArray>(patched.data))
        assertTrue(patched.encoding.isNullOrEmpty())

        // TM9f2a — set with an encoding that could not be decoded (RSL6b), which is kept
        val setEncoded = decodePatch(
            """{ "data": [{ "op": "set", "data": "AQI=", "encoding": "custom/base64" }] }""",
        )
        patched = Message.applyPatch(decode(""""data": "hello""""), setEncoded)
        assertContentEquals(base64("AQI="), assertIs<ByteArray>(patched.data))
        assertEquals("custom", patched.encoding)
    }

    /** A patch that sets the whole of data to the JSON value [text]. */
    private fun setJson(text: String): String =
        JsonObject().apply {
            add("data", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("op", "set")
                    addProperty("data", text)
                    addProperty("encoding", "json")
                })
            })
        }.toString()

    /**
     * @UTS rest/unit/TM9f2d/append-whole-non-string-0
     */
    @Test
    fun `TM9f2d, TM9e - rejects whole-data operations that cannot be applied`() {
        val message = decode(""""data": "{\"a\":1}", "encoding": "json"""")

        val append = decodePatch("""{ "data": [{ "op": "append", "data": "x" }] }""")
        assertFailsWith40038 { Message.applyPatch(message, append) }

        val remove = decodePatch("""{ "data": [{ "op": "remove" }] }""")
        assertFailsWith40038 { Message.applyPatch(message, remove) }

        // A string cannot be appended to binary data, nor binary to a string
        val binary = decode(""""data": "AQI=", "encoding": "base64"""")
        assertFailsWith40038 { Message.applyPatch(binary, append) }

        val appendBinary = decodePatch("""{ "data": [{ "op": "append", "data": "AQI=", "encoding": "base64" }] }""")
        assertFailsWith40038 { Message.applyPatch(decode(""""data": "text""""), appendBinary) }

        // TM9f2b, TM9f2c — the operation's data must be a string or binary
        val appendJson = decodePatch("""{ "data": [{ "op": "append", "data": "1", "encoding": "json" }] }""")
        for (target in listOf(decode(), decode(""""data": "text""""))) {
            assertFailsWith40038 { Message.applyPatch(target, appendJson) }
        }
    }

    /**
     * @UTS rest/unit/TM9e/atomic-rejection-0
     */
    @Test
    fun `TM9e - rejects the whole patch if any operation is rejected`() {
        val message = decode(""""data": "{\"a\":\"x\"}", "encoding": "json", "extras": { "headers": { "h": "v" } }""")
        val patch = decodePatch(
            """
            {
              "data": [
                { "op": "append", "path": "/a", "data": "y" },
                { "op": "append", "path": "/missing", "data": "y" }
              ],
              "extras": { "headers": [{ "op": "set", "key": "h", "value": "w" }] }
            }
            """,
        )

        assertFailsWith40038 { Message.applyPatch(message, patch) }

        assertEquals(json("""{ "a": "x" }"""), message.data)
        assertEquals(json("""{ "headers": { "h": "v" } }"""), message.extras.asJsonObject())
    }

    /**
     * @UTS rest/unit/TM9f3/invalid-operations-rejected-0
     */
    @Test
    fun `TM9f1, TM9f3, TM9f3i, TM9e - rejects operations that cannot be applied`() {
        val cases = listOf(
            """{ "a": 1 }""" to """{ "op": "append", "path": "/a", "data": "x" }""", // TM9f3f: not a string
            """{ "a": [] }""" to """{ "op": "append", "path": "/a/-", "data": "x" }""", // TM9f3f: "-"
            """{ "a": "x" }""" to """{ "op": "append", "path": "/a", "data": "1", "encoding": "json" }""", // TM9f3f: data is not a string
            """{ "a": [] }""" to """{ "op": "remove", "path": "/a/-" }""", // TM9f3g: "-"
            """{ "a": [] }""" to """{ "op": "set", "path": "/a/0", "data": "x" }""", // TM9f3e: no element 0
            """{ "a": [1] }""" to """{ "op": "set", "path": "/a/01", "data": "x" }""", // TM9f3e: leading zero is not an index
            """{ "a": 1 }""" to """{ "op": "set", "path": "/a/b", "data": "x" }""", // TM9f3c: parent is a number
            """{ "a": 1 }""" to """{ "op": "set", "path": "/x/y", "data": "x" }""", // TM9f3b: /x does not exist
            """{ "a": 1 }""" to """{ "op": "set", "path": "a", "data": "x" }""", // TM9f3a: no leading "/"
            """{ "a": 1 }""" to """{ "op": "set", "path": "/~2", "data": "x" }""", // TM9f3a: invalid "~" escape
            """{ "a": 1 }""" to """{ "op": "remove", "path": "/b" }""", // TM9f3g: /b does not exist
            """{ "a": 1 }""" to """{ "op": "move", "path": "/a" }""", // TM9f1: unknown op
            """{ "a": 1 }""" to """{ "op": "set", "path": "/a", "data": "x", "encoding": "custom" }""", // TM9f1: encoding not json
            """{ "a": 1 }""" to """{ "op": "set", "path": "/a", "data": "AQI=", "encoding": "base64" }""", // TM9f3i: binary value
        )

        for ((data, op) in cases) {
            val text = json(data).toString()
            for (message in listOf(
                decodeWithData(text, "json"), // decoded JSON
                decodeWithData(text, null), // JSON text
            )) {
                val patch = decodePatch("""{ "data": [$op] }""")
                val error = assertFailsWith<AblyException>("$data with $op on ${message.data?.javaClass}") {
                    Message.applyPatch(message, patch)
                }.errorInfo
                assertEquals(40038, error.code)
                assertEquals(400, error.statusCode)
            }
        }

        // TM9f3 — a path operation on data that is not a JSON object or array
        val notContainer = decode(""""data": "plain text"""")
        val patch = decodePatch("""{ "data": [{ "op": "set", "path": "/a", "data": "x" }] }""")
        assertEquals(40038, assertFailsWith<AblyException> { Message.applyPatch(notContainer, patch) }.errorInfo.code)

        // TM9f1 — an encoding other than json cannot be applied to an append to the whole of data either
        val appendEncoded = decodePatch("""{ "data": [{ "op": "append", "data": "x", "encoding": "custom" }] }""")
        assertFailsWith40038 { Message.applyPatch(decode(""""data": "text""""), appendEncoded) }
    }

    /**
     * @UTS rest/unit/TM9g1/remove-missing-header-0
     */
    @Test
    fun `TM9g1 - rejects removing a header that does not exist`() {
        val message = decode(""""data": "x"""")
        val patch = decodePatch("""{ "extras": { "headers": [{ "op": "remove", "key": "h" }] } }""")

        assertFailsWith40038 { Message.applyPatch(message, patch) }
    }

    /**
     * @UTS rest/unit/TM9g1/set-header-adds-extras-1
     */
    @Test
    fun `TM9g1 - set header adds extras and headers when absent`() {
        val message = decode(""""data": "x"""")
        val patch = decodePatch("""{ "extras": { "headers": [{ "op": "set", "key": "status", "value": "done" }] } }""")

        assertEquals(json("""{ "headers": { "status": "done" } }"""), Message.applyPatch(message, patch).extras.asJsonObject())
    }

    /**
     * @UTS rest/unit/TM9g2/user-claim-operations-0
     */
    @Test
    fun `TM9d, TM9g2, TM9g4 - sets or removes the user claim, ignoring the patch's own extras`() {
        val message = decode(""""data": "x", "extras": { "headers": { "h": "v" }, "userClaim": "moderator" }""")

        val set = decodePatch(
            """{ "data": [{ "op": "append", "data": "y" }], "extras": { "userClaim": { "op": "set", "value": "guest" } } }""",
            """"extras": { "push": { "notification": { "title": "t" } }, "userClaim": "guest" }""",
        )
        val patched = Message.applyPatch(message, set)
        assertEquals(json("""{ "headers": { "h": "v" }, "userClaim": "guest" }"""), patched.extras.asJsonObject())
        assertEquals("v2", patched.version.serial)

        val remove = decodePatch(
            """{ "data": [{ "op": "append", "data": "y" }], "extras": { "userClaim": { "op": "remove" } } }""",
        )
        assertEquals(json("""{ "headers": { "h": "v" } }"""), Message.applyPatch(message, remove).extras.asJsonObject())

        // Removing a missing claim succeeds, and leaves no extras (TM9g4)
        val unclaimed = decode(""""data": "x"""")
        assertNull(Message.applyPatch(unclaimed, remove).extras)
    }

    /**
     * @UTS rest/unit/TM9g3/privileged-remove-0
     */
    @Test
    fun `TM9g3 - removes privileged extras`() {
        val message = decode(""""data": "x", "extras": { "headers": { "h": "v" }, "privileged": { "skipRule": "*" } }""")
        val patch = decodePatch(
            """{ "extras": { "headers": [{ "op": "set", "key": "h", "value": "w" }], "privileged": { "op": "remove" } } }""",
        )

        assertEquals(json("""{ "headers": { "h": "w" } }"""), Message.applyPatch(message, patch).extras.asJsonObject())
    }

    /**
     * @UTS rest/unit/TM9a/reject-non-patch-or-serial-0
     */
    @Test
    fun `TM9a, TM9b - rejects a patch for another message, or a message that is not a patch`() {
        val message = decode(""""data": "x"""")

        // TM9b
        val other = decodePatch("""{ "data": [{ "op": "append", "data": "y" }] }""", """"serial": "s2"""")
        assertFailsWith40000 { Message.applyPatch(message, other) }

        // TM9a
        assertFailsWith40000 { Message.applyPatch(message, message) }
    }

    /**
     * @UTS rest/unit/TM9f4/reserved-member-name-0
     */
    @Test
    fun `TM9f4 - sets a member named like a language-reserved key as an ordinary member`() {
        val message = decode(""""data": "{}", "encoding": "json"""")
        val patch = decodePatch(
            """{ "data": [{ "op": "set", "path": "/__proto__", "data": "{\"polluted\":true}", "encoding": "json" }] }""",
        )

        val patched = Message.applyPatch(message, patch)

        val data = assertIs<JsonObject>(patched.data)
        assertEquals(setOf("__proto__"), data.keySet())
        assertEquals(json("""{ "polluted": true }"""), data["__proto__"])
    }

    /** A message whose wire data is [text], with [encoding]. */
    private fun decodeWithData(text: String, encoding: String?): Message =
        Message.fromEncoded(JsonObject().apply {
            addProperty("serial", "s1")
            addProperty("timestamp", 1)
            addProperty("data", text)
            if (encoding != null) addProperty("encoding", encoding)
        }, null)
}
