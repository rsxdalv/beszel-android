package dev.beszel.core.testutil

import com.google.crypto.tink.subtle.Ed25519Sign
import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.CborWriter
import dev.beszel.core.cbor.asMap
import dev.beszel.core.crypto.SshWire
import dev.beszel.core.proto.Action
import dev.beszel.core.wire.buildMap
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the scripted hub does for the n-th incoming connection. */
open class HubScript {
    /** Reply to the upgrade request with this HTTP status instead of upgrading (e.g. 401). */
    open var rejectWithStatus: Int? = null
    open var sendChallenge = true
    /** Send a binary message of this many bytes before anything else (hostile hub). */
    open var oversizedFirstMessageBytes = 0
    /** The hub sets NeedSysInfo for universal-token registrations. */
    open var needSysInfo = false
    /** Sign the challenge with a different key (impersonating hub). */
    open var signWithWrongKey = false
    /** Send a GetData before the challenge was answered. */
    open var requestDataBeforeVerification = false
    /** After the fingerprint answer: number of GetData requests, `dataIntervalMs` apart (first one immediately). */
    open var dataRequests = 1
    open var dataIntervalMs = 0L
    /** Also send the side requests the real hub fires after the first poll. */
    open var sendSideRequests = true
    /** Close the socket (code 1001) this long after the verified handshake; null = keep open. */
    open var closeAfterMs: Long? = null
    /** Close with this reason right after receiving the fingerprint answer (hub-side rejection like "fingerprint mismatch"). */
    open var closeReasonAfterFingerprint: String? = null
}

/**
 * A scripted stand-in for the Beszel hub's agent endpoint (MockWebServer), speaking the real request framing:
 * HubRequest {0: action, 1: data, 2: id}; the challenge is the ed25519 signature of the token with the hub key.
 */
class FakeHub(val token: String = "test-token-123", private val tls: javax.net.ssl.SSLSocketFactory? = null) : AutoCloseable {
    val keyPair: Ed25519Sign.KeyPair = Ed25519Sign.KeyPair.newKeyPair()
    val authorizedKey: String get() = authorizedKey(keyPair.publicKey)
    val server = MockWebServer()
    val connectTimes = CopyOnWriteArrayList<Long>()
    val upgradeRequests = CopyOnWriteArrayList<RecordedRequest>()
    val connections = CopyOnWriteArrayList<HubSide>()
    @Volatile var script: (Int) -> HubScript = { HubScript() }
    /** Sent as `Location` when a script rejects with a 3xx status. */
    @Volatile var redirectTo: String? = null
    private val count = AtomicInteger()

    init {
        if (tls != null) server.useHttps(tls, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = count.getAndIncrement()
                connectTimes += System.nanoTime() / 1_000_000
                upgradeRequests += request
                val s = script(n)
                s.rejectWithStatus?.let { code ->
                    return MockResponse().setResponseCode(code).setBody("rejected").also { r -> redirectTo?.let { r.setHeader("Location", it) } }
                }
                val side = HubSide(this@FakeHub, s)
                connections += side
                return MockResponse().withWebSocketUpgrade(side)
            }
        }
        server.start()
    }

    val url: String get() = "${if (tls != null) "https" else "http"}://${server.hostName}:${server.port}"
    val connectionCount: Int get() = count.get()

    override fun close() { try { server.shutdown() } catch (e: Exception) { } }

    companion object {
        fun authorizedKey(pub: ByteArray, comment: String = "fake-hub") =
            "ssh-ed25519 " + Base64.getEncoder().encodeToString(SshWire.blob { string("ssh-ed25519"); string(pub) }) + " $comment"

        fun hubRequest(action: Int, id: Long?, data: CborWriter.() -> Unit = {}, hasData: Boolean = true): ByteArray =
            CborWriter().buildMap {
                put(0) { uint(action.toLong()) }
                if (hasData) put(1) { data() }
                if (id != null) put(2) { uint(id) }
            }.toByteArray()
    }
}

class HubSide(private val hub: FakeHub, private val s: HubScript) : WebSocketListener() {
    val received = LinkedBlockingQueue<Map<Any?, Any?>>()
    val allReceived = CopyOnWriteArrayList<Map<Any?, Any?>>()
    @Volatile var closedByPeer = false
    @Volatile var closeCode = -1
    @Volatile var closeReason = ""
    @Volatile var failure: Throwable? = null
    @Volatile var verified = false
    @Volatile private var ws: WebSocket? = null
    private val timers = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fakehub-timer").apply { isDaemon = true } }
    private var nextId = 1L
    val getDataResponses = AtomicInteger()
    val headers: okhttp3.Headers? = null

    private fun sig(wrong: Boolean): ByteArray {
        val key = if (wrong) Ed25519Sign.KeyPair.newKeyPair().privateKey else hub.keyPair.privateKey
        return Ed25519Sign(key).sign(hub.token.toByteArray())
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        ws = webSocket
        if (s.oversizedFirstMessageBytes > 0) webSocket.send(ByteArray(s.oversizedFirstMessageBytes).toByteString())
        if (s.requestDataBeforeVerification) {
            webSocket.send(FakeHub.hubRequest(Action.GET_DATA, nextId++, { mapHeader(2).uint(0).uint(60000).uint(1).bool(true) }).toByteString())
        }
        if (s.sendChallenge) {
            val signature = sig(s.signWithWrongKey)
            webSocket.send(FakeHub.hubRequest(Action.CHECK_FINGERPRINT, 1, { mapHeader(2).uint(0).bytes(signature).uint(1).bool(s.needSysInfo) }).toByteString())
            nextId = 2
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        val m = CborReader.decode(bytes.toByteArray()).asMap()!!
        allReceived += m
        received.add(m)
        val id = m[0L] as? Long
        if (id == 1L && m.containsKey(2L) && !verified) { // fingerprint answer
            verified = true
            if (s.closeReasonAfterFingerprint != null) {
                webSocket.close(1000, s.closeReasonAfterFingerprint)
                return
            }
            scheduleRequests(webSocket)
        }
        if (m.containsKey(1L)) getDataResponses.incrementAndGet()
    }

    private fun scheduleRequests(webSocket: WebSocket) {
        for (i in 0 until s.dataRequests) {
            timers.schedule({
                try {
                    webSocket.send(FakeHub.hubRequest(Action.GET_DATA, 100L + i, { mapHeader(2).uint(0).uint(60000).uint(1).bool(i == 0) }).toByteString())
                    if (i == 0 && s.sendSideRequests) {
                        webSocket.send(FakeHub.hubRequest(Action.GET_SMART_DATA, 200, hasData = false).toByteString())
                        webSocket.send(FakeHub.hubRequest(Action.GET_ZFS_DATA, 201, { mapHeader(1).uint(0).bool(false) }).toByteString())
                        webSocket.send(FakeHub.hubRequest(Action.SYNC_NETWORK_MONITORS, 202, { mapHeader(1).uint(0).uint(0) }).toByteString())
                    }
                } catch (e: Exception) { }
            }, i * s.dataIntervalMs, TimeUnit.MILLISECONDS)
        }
        s.closeAfterMs?.let { ms -> timers.schedule({ try { webSocket.close(1001, null) } catch (e: Exception) { } }, ms, TimeUnit.MILLISECONDS) }
    }

    fun sendRaw(b: ByteArray) { ws?.send(b.toByteString()) }

    /** Waits for a message satisfying [pred]. */
    fun awaitMessage(timeoutMs: Long = 5_000, pred: (Map<Any?, Any?>) -> Boolean): Map<Any?, Any?>? {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            allReceived.firstOrNull(pred)?.let { return it }
            if (System.nanoTime() > end) return null
            Thread.sleep(10)
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closedByPeer = true; closeCode = code; closeReason = reason
        webSocket.close(1000, null)
        timers.shutdownNow()
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closedByPeer = true; closeCode = code; closeReason = reason; timers.shutdownNow() }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { failure = t; closedByPeer = true; timers.shutdownNow() }
}
