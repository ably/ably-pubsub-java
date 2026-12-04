package io.ably.pubsub.uts.integration.proxy.realtime

import io.ably.pubsub.http.Auth
import io.ably.pubsub.realtime.ChannelState
import io.ably.pubsub.realtime.ChannelStateListener
import io.ably.pubsub.realtime.ConnectionState
import io.ably.pubsub.types.AblyException
import io.ably.pubsub.types.Callback
import io.ably.pubsub.types.ErrorInfo
import io.ably.pubsub.types.Message
import io.ably.pubsub.types.MessageAction
import io.ably.pubsub.types.PublishResult
import io.ably.pubsub.uts.infra.awaitChannelState
import io.ably.pubsub.uts.infra.awaitState
import io.ably.pubsub.uts.infra.integration.AblyJwt
import io.ably.pubsub.uts.infra.integration.SandboxApp
import io.ably.pubsub.uts.infra.integration.proxy.ProxyManager
import io.ably.pubsub.uts.infra.integration.proxy.ProxySession
import io.ably.pubsub.uts.infra.integration.proxy.connectThroughProxy
import io.ably.pubsub.uts.infra.pollUntil
import io.ably.pubsub.uts.infra.unit.TestRealtimeClient
import io.ably.pubsub.uts.infra.unit.utsSide
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * Proxy integration test against the Ably Sandbox: the uts-proxy injects a `MESSAGE_PATCH` that the
 * spec does not fully define into a real connection, and the test checks that the SDK delivers it with
 * the unknown operation kept, and carries on working. See `uts/docs/proxy.md` for the proxy infrastructure.
 *
 * The client authenticates with a JWT from an `authCallback`, as [AuthReauthTest] does, since basic auth is
 * refused over the proxy's non-TLS connection.
 *
 * Source spec: `realtime/integration/proxy/message_patch_decoding.md`. Spec points: MPD4, TM2v.
 * Unit-test counterparts: `message_patch_types.md` (MPD4), `message_apply_patch.md` (TM9f1).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MessagePatchDecodingTest {

    private lateinit var app: SandboxApp

    @BeforeAll
    fun setUpAll() = runBlocking {
        ProxyManager.ensureProxy()
        app = SandboxApp.create()
    }

    @AfterAll
    fun tearDownAll() = runBlocking {
        if (::app.isInitialized) app.delete()
    }

    /**
     * @UTS realtime/proxy/MPD4/unknown-operation-kept-0
     */
    @Test
    fun `MPD4 - received patch operation with an unknown op is kept`() = runTest {
        val channelName = "message-patch-unknown-op-" + UUID.randomUUID()

        // A clean passthrough session: the patch is injected imperatively once attached
        val session = ProxySession.create(rules = emptyList())

        val client = TestRealtimeClient {
            authCallback = Auth.TokenCallback { params ->
                AblyJwt.sign(
                    app.defaultKey,
                    clientId = params.clientId,
                    clientType = if (utsSide == "server") "server" else null,
                )
            }
            connectThroughProxy(session)
            useBinaryProtocol = false
            autoConnect = false
        }

        try {
            client.connect()
            awaitState(client, ConnectionState.connected, 15.seconds)

            val channel = client.channels.get(channelName)
            val received = CopyOnWriteArrayList<Message>()
            channel.subscribe { received.add(it) }
            awaitChannelState(channel, ChannelState.attached, 15.seconds)

            val channelStateChanges = CopyOnWriteArrayList<ChannelStateListener.ChannelStateChange>()
            channel.on { channelStateChanges.add(it) }

            // Inject a MESSAGE_PATCH with an operation whose op is unknown
            session.triggerAction(
                mapOf(
                    "type" to "inject_to_client",
                    "message" to mapOf(
                        "action" to 15,
                        "channel" to channelName,
                        "id" to "injected:0",
                        "timestamp" to 1700000000000,
                        "messages" to listOf(
                            mapOf(
                                "action" to 6,
                                "serial" to "msg-serial-1",
                                "version" to mapOf("serial" to "version-serial-2", "timestamp" to 1700000000000),
                                "patches" to mapOf(
                                    "data" to listOf(
                                        mapOf("op" to "append", "path" to "/text", "data" to "lo"),
                                        mapOf("op" to "move", "path" to "/a"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )

            pollUntil(10.seconds) { received.size >= 1 }

            // A real message published afterwards still arrives, so the channel is still working
            suspendCancellableCoroutine<PublishResult> { cont ->
                channel.publish("after", "still-working", object : Callback<PublishResult> {
                    override fun onSuccess(result: PublishResult) {
                        if (cont.isActive) cont.resume(result)
                    }

                    override fun onError(reason: ErrorInfo) {
                        if (cont.isActive) cont.resumeWithException(AblyException.fromErrorInfo(reason))
                    }
                })
            }

            pollUntil(10.seconds) { received.size >= 2 }

            // The patch was delivered with both of its operations, in order
            val patch = received[0]
            assertEquals(MessageAction.MESSAGE_PATCH, patch.action)
            assertEquals("msg-serial-1", patch.serial)
            assertEquals("version-serial-2", patch.version.serial)

            val ops = patch.patches.data
            assertEquals(2, ops.size)
            assertEquals("append", ops[0].op)
            assertEquals("/text", ops[0].path)
            assertEquals("lo", ops[0].stringData)

            // The unknown operation is kept as received
            assertEquals("move", ops[1].op)
            assertEquals("/a", ops[1].path)
            assertNull(ops[1].stringData)
            assertNull(ops[1].encoding)

            // The message published afterwards arrived
            assertEquals("after", received[1].name)
            assertEquals("still-working", received[1].data)

            // Neither the channel nor the connection changed state or failed
            assertEquals(0, channelStateChanges.size)
            assertEquals(ChannelState.attached, channel.state)
            assertNull(channel.reason)
            assertEquals(ConnectionState.connected, client.connection.state)
        } finally {
            try {
                client.close()
                awaitState(client, ConnectionState.closed, 10.seconds)
            } finally {
                session.close()
            }
        }
    }
}
