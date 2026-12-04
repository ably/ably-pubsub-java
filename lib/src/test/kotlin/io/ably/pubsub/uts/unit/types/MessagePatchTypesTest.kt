package io.ably.pubsub.uts.unit.types

import com.google.gson.JsonPrimitive
import com.google.gson.JsonParser
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessageAction
import io.ably.pubsub.types.MessagePatchDataOperation
import io.ably.pubsub.types.MessagePatchExtras
import io.ably.pubsub.types.MessagePatchHeaderOperation
import io.ably.pubsub.types.MessagePatchPrivilegedOperation
import io.ably.pubsub.types.MessagePatchUserClaimOperation
import io.ably.pubsub.types.MessagePatches
import io.ably.pubsub.util.Serialisation
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The patch types: [MessagePatches], [MessagePatchDataOperation], [MessagePatchHeaderOperation],
 * [MessagePatchUserClaimOperation] and [MessagePatchPrivilegedOperation]. The spec's `Message.fromEncoded`
 * is [Message.fromEncoded] and `toJson()` is Gson serialization of the [Message]. ably-java's `MessageAction`
 * enum has no `toInt`/`fromInt`: its wire value is its ordinal.
 *
 * Source spec: `rest/unit/types/message_patch_types.md`. Spec points: TM5, TM2v, MPA1, MPA2, MPD2, MPD4,
 * MPD4a, MPD4c, MPD4d, MPH2, MPU2, MPP2.
 */
class MessagePatchTypesTest {

    /**
     * @UTS rest/unit/TM5/message-patch-action-value-0
     */
    @Test
    fun `TM5 - MessageAction includes MESSAGE_PATCH`() {
        assertEquals(6, MessageAction.MESSAGE_PATCH.ordinal)
        assertEquals(MessageAction.MESSAGE_PATCH, MessageAction.values()[6])

        val msg = decode("""{ "serial": "s1", "action": 6 }""")
        assertEquals(MessageAction.MESSAGE_PATCH, msg.action)
    }

    /**
     * @UTS rest/unit/TM2v/patches-parsed-from-wire-0
     */
    @Test
    fun `TM2v, MPA2, MPD2, MPH2, MPU2, MPP2 - received patches are parsed into typed operations`() {
        val msg = decode(
            """
            {
              "action": 6,
              "serial": "msg-serial-1",
              "version": { "serial": "version-serial-2", "timestamp": 1700000002000 },
              "patches": {
                "data": [
                  { "op": "append", "path": "/content/0/text", "data": " more" },
                  { "op": "set", "data": "replaced" },
                  { "op": "remove", "path": "/old" }
                ],
                "extras": {
                  "headers": [
                    { "op": "set", "key": "status", "value": "complete" },
                    { "op": "set", "key": "count", "value": 3 },
                    { "op": "set", "key": "final", "value": true },
                    { "op": "remove", "key": "draft" }
                  ],
                  "userClaim": { "op": "set", "value": "moderator" },
                  "privileged": { "op": "remove" }
                }
              }
            }
            """,
        )

        val patches = assertNotNull(msg.patches)

        val dataOps = patches.data
        assertEquals(3, dataOps.size)
        assertEquals("append", dataOps[0].op)
        assertEquals("/content/0/text", dataOps[0].path)
        assertEquals(" more", dataOps[0].stringData)
        assertEquals("set", dataOps[1].op)
        assertTrue(dataOps[1].path.isNullOrEmpty())
        assertEquals("replaced", dataOps[1].stringData)
        assertEquals("remove", dataOps[2].op)
        assertEquals("/old", dataOps[2].path)
        assertNull(dataOps[2].stringData)

        val headers = patches.extras.headers
        assertEquals(4, headers.size)
        assertEquals("set", headers[0].op)
        assertEquals("status", headers[0].key)
        assertEquals(JsonPrimitive("complete"), headers[0].value)
        assertEquals(JsonPrimitive(3L), headers[1].value)
        assertEquals(JsonPrimitive(true), headers[2].value)
        assertEquals("remove", headers[3].op)
        assertEquals("draft", headers[3].key)
        assertNull(headers[3].value)

        val userClaim = assertIs<MessagePatchUserClaimOperation>(patches.extras.userClaim)
        assertEquals("set", userClaim.op)
        assertEquals("moderator", userClaim.value)

        val privileged = assertIs<MessagePatchPrivilegedOperation>(patches.extras.privileged)
        assertEquals("remove", privileged.op)
    }

    /**
     * @UTS rest/unit/MPD4/patch-values-decoded-0
     */
    @Test
    fun `MPD4, MPD4a, MPD4c, MPD4d - operation values are left as received, keeping JSON values as text`() {
        val msg = decode(
            """
            {
              "action": 6,
              "serial": "s1",
              "patches": {
                "data": [
                  { "op": "set", "path": "/a", "data": "{\"b\":1}", "encoding": "json" },
                  { "op": "set", "path": "/n", "data": "42", "encoding": "json" },
                  { "op": "append", "path": "/d", "data": "text" },
                  { "op": "append", "data": "AQI=", "encoding": "base64" },
                  { "op": "set", "path": "/c", "data": "x", "encoding": "utf-8" },
                  { "op": "set", "data": "AQI=", "encoding": "cipher+aes-128-cbc/base64" }
                ]
              }
            }
            """,
        )

        val ops = msg.patches.data

        // MPD4a — JSON values stay as JSON text, whatever their type
        assertEquals("{\"b\":1}", ops[0].stringData)
        assertEquals("json", ops[0].encoding)
        assertEquals("42", ops[1].stringData)
        assertEquals("json", ops[1].encoding)

        // MPD4 — a string without an encoding is left as it is
        assertEquals("text", ops[2].stringData)
        assertTrue(ops[2].encoding.isNullOrEmpty())

        // MPD4d — binary is decoded from Base64
        assertContentEquals(Base64.getDecoder().decode("AQI="), assertNotNull(ops[3].binaryData))
        assertTrue(ops[3].encoding.isNullOrEmpty())

        // MPD4c — an unexpected encoding is not inverted
        assertEquals("x", ops[4].stringData)
        assertEquals("utf-8", ops[4].encoding)

        // MPD4d, MPD4c — only base64 is decoded, and the rest of the encoding is kept
        assertContentEquals(Base64.getDecoder().decode("AQI="), assertNotNull(ops[5].binaryData))
        assertEquals("cipher+aes-128-cbc", ops[5].encoding)
    }

    /**
     * @UTS rest/unit/MPA2/patches-serialized-to-wire-0
     */
    @Test
    fun `MPA2, MPD2, MPH2 - patches round-trip through toJson`() {
        val msg = Message().apply {
            serial = "s1"
            action = MessageAction.MESSAGE_PATCH
            patches = MessagePatches(
                arrayOf(
                    MessagePatchDataOperation.append("/text", "lo"),
                    MessagePatchDataOperation.remove("/old"),
                ),
                MessagePatchExtras(MessagePatchHeaderOperation.set("status", "complete")),
            )
        }
        val jsonData = Serialisation.gson.toJsonTree(msg).asJsonObject

        assertEquals(6, jsonData["action"].asInt)
        assertEquals("s1", jsonData["serial"].asString)
        assertEquals(
            JsonParser.parseString("""[{ "op": "append", "path": "/text", "data": "lo" }, { "op": "remove", "path": "/old" }]"""),
            jsonData["patches"].asJsonObject["data"],
        )
        assertEquals(
            JsonParser.parseString("""[{ "op": "set", "key": "status", "value": "complete" }]"""),
            jsonData["patches"].asJsonObject["extras"].asJsonObject["headers"],
        )
    }

    private fun decode(json: String): Message =
        Message.fromEncoded(JsonParser.parseString(json).asJsonObject, null)
}
