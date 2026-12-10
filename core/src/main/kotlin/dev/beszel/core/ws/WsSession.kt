package dev.beszel.core.ws

import dev.beszel.core.AgentConfig
import dev.beszel.core.AgentLogger
import dev.beszel.core.ConnectionState
import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.asMap
import dev.beszel.core.cbor.boolAt
import dev.beszel.core.cbor.bytesAt
import dev.beszel.core.crypto.HubVerifier
import dev.beszel.core.proto.Action
import dev.beszel.core.proto.AgentCore
import dev.beszel.core.proto.HubRequest
import dev.beszel.core.proto.Reply
import dev.beszel.core.proto.ReplyEncoder
import dev.beszel.core.wire.ConnectionType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** How one WebSocket connection ended. */
class SessionOutcome(
    val kind: Kind,
    val message: String?,
    /** The hub's challenge was verified at some point. */
    val verified: Boolean,
    val livedMs: Long,
) {
    enum class Kind {
        /** Could not connect / upgrade / get a valid challenge. */
        CONNECT_FAILED,
        /** Token rejected (HTTP 401/403/400), signature check failed, hub closed with a rejection reason. */
        AUTH_FAILED,
        /** Verified, then closed by the hub or the network. */
        LOST,
        /** We closed it (stop / window end). */
        LOCAL_CLOSE,
    }
}

/** Hooks from a session to its owner. Called on internal threads. */
interface SessionHost {
    fun onState(state: ConnectionState)
    fun onRequestServed(action: Int)
}

/**
 * One agent -> hub WebSocket connection (agent/client.go): open, answer the hub's CheckFingerprint challenge after
 * verifying the hub's ed25519 signature of our token, then serve requests until the socket ends.
 *
 * Requests are answered on a private single thread so a slow `sample()` never blocks OkHttp's reader (pings/pongs).
 */
internal class WsSession(
    private val config: AgentConfig,
    private val core: AgentCore,
    private val verifier: HubVerifier,
    private val fingerprint: String,
    private val client: OkHttpClient,
    private val host: SessionHost,
    /** The SSH port reported to the hub on registration (the port actually bound, not 0); null = not listening. */
    private val sshPort: () -> Int? = { null },
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Called once the hub's signature checked out (lifts the pre-verification read limit of [HttpClients]). */
    private val onVerified: () -> Unit = {},
) {
    private val log = config.safeLogger
    private val done = CountDownLatch(1)
    private val finished = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var verified = false
    @Volatile private var opened = false
    @Volatile private var closeRequested = false
    @Volatile private var outcome: SessionOutcome? = null
    private var startedAtMs = 0L
    private val workers = ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
        Thread(r, "beszel-ws-handler-${COUNTER.incrementAndGet()}").apply { isDaemon = true }
    }).apply { setRemoveOnCancelPolicy(true) }

    fun start() {
        startedAtMs = nowMs()
        host.onState(ConnectionState.CONNECTING)
        val url = config.webSocketUrl ?: throw IllegalStateException("no hubUrl")
        val rb = Request.Builder().url(url)
            .header("User-Agent", config.userAgent)
            .header("X-Token", config.authToken)
            .header("X-Beszel", config.agentVersion)
        for ((k, v) in config.hubHeaders) {
            if (k.equals("X-Token", true) || k.equals("X-Beszel", true)) {
                log.log(AgentLogger.Level.WARN, "ignoring reserved HUB_HEADERS entry $k", null)
                continue
            }
            // A configured User-Agent replaces ours; any other repeated name is sent as an additional header.
            if (k.equals("User-Agent", true)) rb.header(k, v) else rb.addHeader(k, v)
        }
        ws = client.newWebSocket(rb.build(), Listener())
    }

    /** Blocks until the connection ended (or [timeoutMs]); returns true if it ended. */
    fun await(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun isVerified() = verified
    fun outcome(): SessionOutcome? = outcome

    /** Graceful close (hub sees a normal 1000 close); falls back to cancel() if the peer does not answer. */
    fun close(reason: String) {
        closeRequested = true
        val w = ws
        if (w != null) w.close(1000, reason) else finish(SessionOutcome.Kind.LOCAL_CLOSE, null)
    }

    /** Hard stop: drops the socket immediately. */
    fun cancel() {
        closeRequested = true
        ws?.cancel()
        finish(SessionOutcome.Kind.LOCAL_CLOSE, null)
    }

    private fun finish(kind: SessionOutcome.Kind, message: String?) {
        if (!finished.compareAndSet(false, true)) return
        outcome = SessionOutcome(kind, message?.let { config.scrub(it) }, verified, nowMs() - startedAtMs)
        workers.shutdownNow()
        host.onState(ConnectionState.DISCONNECTED)
        done.countDown()
    }

    private fun send(reply: Reply, id: Long?, action: Int) {
        val payload = ReplyEncoder.encode(reply, id, wrap = id != null)
        val w = ws ?: return
        if (!w.send(payload.toByteString())) {
            log.log(AgentLogger.Level.WARN, "send failed (queue full or closed), dropping connection", null)
            w.cancel()
            return
        }
        if (reply !is Reply.Error) {
            if (action == Action.GET_DATA) servedData = true
            host.onRequestServed(action)
        }
    }

    /** Records the real reason first (the following onClosed/onFailure must not overwrite it), then closes the socket. */
    private fun fail(kind: SessionOutcome.Kind, message: String, closeCode: Int = 1008) {
        log.log(AgentLogger.Level.WARN, "connection failed: $message", null)
        if (outcomeHint == null) outcomeHint = kind to message
        ws?.close(closeCode, message.take(100))
        // The peer may never complete the close handshake; do not hang.
        try { workers.schedule({ ws?.cancel() }, 2, TimeUnit.SECONDS) } catch (e: java.util.concurrent.RejectedExecutionException) { }
    }
    @Volatile private var outcomeHint: Pair<SessionOutcome.Kind, String>? = null
    @Volatile private var servedData = false

    private fun handleRequest(bytes: ByteArray) {
        val req = try { HubRequest.parse(bytes, if (verified) CborReader.DEFAULT_MAX_ITEMS else MAX_ITEMS_BEFORE_VERIFICATION) } catch (e: Exception) {
            log.log(AgentLogger.Level.WARN, "unparseable hub request ignored: ${e.message}", null); return
        }
        if (req.action == Action.CHECK_FINGERPRINT) { handleChallenge(req); return }
        if (!verified) {
            // The real agent silently ignores these. We additionally drop the connection: a peer that asks for data
            // before proving it holds the hub key is not the hub.
            fail(SessionOutcome.Kind.AUTH_FAILED, "request ${req.action} before hub verification")
            return
        }
        val reply = core.handle(req, ConnectionType.WEBSOCKET)
        send(reply, req.id, req.action)
    }

    private fun handleChallenge(req: HubRequest) {
        val m = req.data.asMap()
        val sig = m?.bytesAt(0)
        if (sig == null || !verifier.verifyToken(config.authToken, sig)) {
            fail(SessionOutcome.Kind.AUTH_FAILED, "invalid hub signature - check the hub public key")
            return
        }
        val needSysInfo = m.boolAt(1) ?: false
        verified = true
        onVerified()
        host.onState(ConnectionState.CONNECTED)
        val reply = if (needSysInfo) {
            Reply.Fingerprint(
                fingerprint,
                hostname = core.deviceInfo().hostname,
                port = (sshPort()?.takeIf { it > 0 } ?: 45876).toString(),
                name = config.systemName,
            )
        } else Reply.Fingerprint(fingerprint)
        send(reply, req.id, req.action)
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened = true
            host.onState(ConnectionState.VERIFYING)
            // The hub sends CheckFingerprint immediately; no challenge = not a Beszel hub.
            try {
                workers.schedule({
                    if (!verified && !finished.get()) fail(SessionOutcome.Kind.CONNECT_FAILED, "hub sent no challenge within ${config.verifyTimeoutMs} ms", 1002)
                }, config.verifyTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.RejectedExecutionException) { /* already finished */ }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (tooLarge(bytes.size)) return
            val data = bytes.toByteArray()
            try {
                workers.execute {
                    try { handleRequest(data) } catch (e: Exception) {
                        log.log(AgentLogger.Level.ERROR, "request handling crashed", e)
                    }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) { /* shutting down */ }
        }

        override fun onMessage(webSocket: WebSocket, text: String) { tooLarge(text.length) /* the hub speaks binary CBOR only */ }

        /**
         * A message is limited before anything decodes it. Note OkHttp 4 has no frame limit of its own and buffers a
         * message before calling us, so this bounds what the agent does with it, not what a hostile peer can make
         * OkHttp buffer (see docs/CORE_API.md).
         */
        private fun tooLarge(size: Int): Boolean {
            val limit = if (verified) MAX_MESSAGE_BYTES else MAX_MESSAGE_BYTES_BEFORE_VERIFICATION
            if (size <= limit) return false
            fail(if (verified) SessionOutcome.Kind.LOST else SessionOutcome.Kind.CONNECT_FAILED, "hub sent a message of $size bytes (limit $limit)", 1009)
            return true
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val hint = outcomeHint
            when {
                closeRequested -> finish(SessionOutcome.Kind.LOCAL_CLOSE, null)
                hint != null -> finish(hint.first, hint.second)
                // The hub closes with its error text as reason when it rejects us after the challenge
                // (hub/agent_connect.go: "fingerprint mismatch", "no matching fingerprints", ...); deliberate
                // closes (token rotated, system removed) carry no text.
                reason.isNotEmpty() && !servedData -> finish(SessionOutcome.Kind.AUTH_FAILED, "hub rejected the connection: $reason")
                reason.isNotEmpty() -> finish(SessionOutcome.Kind.LOST, "hub closed the connection: $reason")
                else -> finish(if (verified) SessionOutcome.Kind.LOST else SessionOutcome.Kind.CONNECT_FAILED, "closed by hub ($code)")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val hint = outcomeHint
            val code = response?.code
            when {
                closeRequested -> finish(SessionOutcome.Kind.LOCAL_CLOSE, null)
                hint != null -> finish(hint.first, hint.second)
                code == 401 || code == 403 -> finish(SessionOutcome.Kind.AUTH_FAILED, "hub rejected the token (HTTP $code)")
                code == 400 -> finish(SessionOutcome.Kind.AUTH_FAILED, "hub rejected the request (HTTP 400): bad token or headers")
                t is CleartextRefusedException -> finish(SessionOutcome.Kind.CONNECT_FAILED, t.message ?: "unencrypted hub on a public address refused")
                code != null && code in 300..399 -> finish(SessionOutcome.Kind.CONNECT_FAILED, "hub answered with a redirect (HTTP $code); redirects are not followed so the token is never sent to another address - configure the final hub URL")
                code != null -> finish(SessionOutcome.Kind.CONNECT_FAILED, "unexpected HTTP $code from hub (is the URL a Beszel hub?)")
                else -> finish(
                    if (verified) SessionOutcome.Kind.LOST else SessionOutcome.Kind.CONNECT_FAILED,
                    "${t.javaClass.simpleName}: ${t.message}",
                )
            }
        }
    }

    private companion object {
        val COUNTER = AtomicInteger()
        /** The challenge is ~100 bytes; nothing legitimate before verification comes close to this. */
        const val MAX_MESSAGE_BYTES_BEFORE_VERIFICATION = 256 * 1024
        const val MAX_MESSAGE_BYTES = 4 * 1024 * 1024
        const val MAX_ITEMS_BEFORE_VERIFICATION = 1_000
    }
}
