package dev.beszel.agent.testutil

import com.google.crypto.tink.subtle.Ed25519Sign
import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.CborWriter
import dev.beszel.core.cbor.asMap
import dev.beszel.core.crypto.SshWire
import dev.beszel.core.proto.Action
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A scripted stand-in for the Beszel hub's agent endpoint (MockWebServer), speaking the real request framing
 * (HubRequest {0: action, 1: data, 2: id}); the challenge is the ed25519 signature of the token with the hub key.
 * A reduced copy of :core's test FakeHub (test fixtures are not shared between modules).
 */
class FakeHub(val token: String = "test-token-123") : AutoCloseable {
    val keyPair: Ed25519Sign.KeyPair = Ed25519Sign.KeyPair.newKeyPair()
    val authorizedKey: String get() = authorizedKey(keyPair.publicKey)
    val server = MockWebServer()
    val upgradeRequests = CopyOnWriteArrayList<RecordedRequest>()
    val connections = CopyOnWriteArrayList<HubSide>()

    /** Number of GetData requests the hub sends after a verified handshake (first one at once). */
    @Volatile var dataRequests = 1
    @Volatile var rejectWithStatus: Int? = null
    @Volatile var sendSideRequests = true
    private val count = AtomicInteger()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                count.getAndIncrement()
                upgradeRequests += request
                rejectWithStatus?.let { return MockResponse().setResponseCode(it).setBody("rejected") }
                val side = HubSide(this@FakeHub)
                connections += side
                return MockResponse().withWebSocketUpgrade(side)
            }
        }
        server.start()
    }

    val url: String get() = "http://${server.hostName}:${server.port}"
    val connectionCount: Int get() = count.get()

    /** True once at least [n] connections were verified (answered the fingerprint challenge). */
    fun verifiedConnections(): Int = connections.count { it.verified }

    override fun close() {
        try { server.shutdown() } catch (_: Exception) { }
    }

    companion object {
        fun authorizedKey(pub: ByteArray, comment: String = "fake-hub") =
            "ssh-ed25519 " + Base64.getEncoder().encodeToString(SshWire.blob { string("ssh-ed25519"); string(pub) }) + " $comment"

        /** HubRequest as CBOR: map with int keys 0 (action), optional 1 (data), optional 2 (id), keys ascending. */
        fun hubRequest(action: Int, id: Long?, data: (CborWriter.() -> Unit)? = null): ByteArray {
            val w = CborWriter()
            w.mapHeader(1 + (if (data != null) 1 else 0) + (if (id != null) 1 else 0))
            w.uint(0).uint(action.toLong())
            if (data != null) { w.uint(1); w.data() }
            if (id != null) w.uint(2).uint(id)
            return w.toByteArray()
        }
    }
}

class HubSide(private val hub: FakeHub) : WebSocketListener() {
    val allReceived = CopyOnWriteArrayList<Map<Any?, Any?>>()
    @Volatile var closedByPeer = false
    @Volatile var closeCode = -1
    @Volatile var verified = false
    @Volatile var failure: Throwable? = null
    private val dataResponses = AtomicInteger()
    val getDataResponses: Int get() = dataResponses.get()
    private val timers = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "fakehub-timer").apply { isDaemon = true }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        val signature = Ed25519Sign(hub.keyPair.privateKey).sign(hub.token.toByteArray())
        webSocket.send(
            FakeHub.hubRequest(Action.CHECK_FINGERPRINT, 1) { mapHeader(2).uint(0).bytes(signature).uint(1).bool(false) }.toByteString(),
        )
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        val m = CborReader.decode(bytes.toByteArray()).asMap()!!
        allReceived += m
        val id = m[0L] as? Long
        if (id == 1L && m.containsKey(2L) && !verified) { // the agent's fingerprint answer
            verified = true
            for (i in 0 until hub.dataRequests) {
                timers.schedule({
                    try {
                        webSocket.send(FakeHub.hubRequest(Action.GET_DATA, 100L + i) { mapHeader(2).uint(0).uint(60000).uint(1).bool(i == 0) }.toByteString())
                        if (i == 0 && hub.sendSideRequests) {
                            webSocket.send(FakeHub.hubRequest(Action.GET_SMART_DATA, 200).toByteString())
                        }
                    } catch (_: Exception) { }
                }, i * 200L, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        } else if (m.containsKey(1L)) {
            dataResponses.incrementAndGet()
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closedByPeer = true; closeCode = code
        webSocket.close(1000, null)
        timers.shutdownNow()
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closedByPeer = true; closeCode = code; timers.shutdownNow() }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failure = t; closedByPeer = true; timers.shutdownNow() }
}
