package dev.beszel.core.ssh

import dev.beszel.core.AgentConfig
import dev.beszel.core.AgentLogger
import dev.beszel.core.PeerFilter
import dev.beszel.core.SshServerConfig
import dev.beszel.core.SshStatus
import dev.beszel.core.cbor.CborReader
import dev.beszel.core.proto.AgentCore
import dev.beszel.core.proto.Action
import dev.beszel.core.proto.HubRequest
import dev.beszel.core.proto.Reply
import dev.beszel.core.proto.ReplyEncoder
import dev.beszel.core.wire.ConnectionType
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * EXPERIMENTAL: hub -> agent SSH server (the hub dials this device, like for a normal Beszel agent on :45876).
 * Only the hub's ed25519 key (from [AgentConfig.hubPublicKeys]) is authorised and only peers [SshServerConfig.peerFilter]
 * accepts get an answer; pending peers are limited per address; no pty, no exec, no forwarding; 70 s idle
 * timeout; server version `SSH-2.0-beszel_<agentVersion>`. Per session it behaves like `agent/server.go` of the Go agent,
 * gated by the hub version taken from the client's identification string:
 *  - hub >= 0.13.0: reads one CBOR `HubRequest` from stdin and writes one `AgentResponse` ({1: SystemData} etc.);
 *    CheckFingerprint is answered with Error "unsupported action"; an unparsable request falls back to the one-shot payload.
 *  - hub 0.12.x: one-shot payload, i.e. the bare CBOR CombinedData, written without waiting for a request.
 *  - hub < 0.12.0 (or unparsable): the Go agent answers with JSON. NOT implemented; the session exits with status 1.
 * Verified against a real hub on a JVM; NOT verified on a real Android device (see docs/CORE_API.md).
 */
internal class SshAgentServer(
    private val config: AgentConfig,
    private val cfg: SshServerConfig,
    private val core: AgentCore,
    private val host: Host,
    /** See [SshServerConnection]; only tests lower it. */
    private val maxPacketsPerKey: Long = SshServerConnection.MAX_PACKETS_PER_KEY,
    private val serverSocketFactory: () -> ServerSocket = { ServerSocket() },
) {
    interface Host {
        fun onStatus(s: SshStatus)
        fun onRequestServed(action: Int)
    }

    private val log = config.logger
    private val lock = Any()
    private val threadIds = AtomicInteger()
    /** Every open connection with its [PeerFilter.addressKey]; insertion order = age (eviction picks the oldest). */
    private val connections = LinkedHashMap<SshServerConnection, String>()
    private val connectionThreads = HashSet<Thread>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var authenticated = 0
    private var lastError: String? = null
    private var stopped = false
    private var refusedPeers = 0
    private var lastRefusedPeer: String? = null
    private var lastRefusalReportNanos = 0L
    private lateinit var hostKey: SshHostKey

    /** The port actually bound (differs from [SshServerConfig.port] when that is 0); 0 while not listening. */
    val boundPort: Int get() = synchronized(lock) { serverSocket?.localPort ?: 0 }

    /** Binds and starts accepting. A bind failure is reported through [Host.onStatus] (and logged), not thrown. */
    fun start() {
        synchronized(lock) {
            if (serverSocket != null) return
            stopped = false
            refusedPeers = 0; lastRefusedPeer = null
            hostKey = SshHostKey.loadOrCreate(config.dataDir, log)
            val ss = try {
                serverSocketFactory().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName(cfg.bindAddress), cfg.port))
                }
            } catch (e: IOException) {
                lastError = "cannot listen on ${cfg.bindAddress}:${cfg.port}: ${e.message}"
                log.log(AgentLogger.Level.ERROR, lastError!!, e)
                publish()
                return
            }
            serverSocket = ss
            acceptThread = newThread("beszel-ssh-accept") { acceptLoop(ss) }.also { it.start() }
            log.log(AgentLogger.Level.INFO, "ssh server listening on ${cfg.bindAddress}:${ss.localPort}", null)
            publish()
        }
    }

    /** Closes the listener and every connection and joins the threads (bounded). Safe to call repeatedly. */
    fun stop() {
        val accept: Thread?
        val conns: List<SshServerConnection>
        val threads: List<Thread>
        synchronized(lock) {
            stopped = true
            serverSocket?.let { try { it.close() } catch (e: IOException) { } }
            serverSocket = null
            accept = acceptThread; acceptThread = null
            accept?.interrupt() // wakes a back-off sleep after a failed accept()
            conns = connections.keys.toList()
            threads = connectionThreads.toList()
        }
        conns.forEach { it.close() }
        if (accept !== Thread.currentThread()) accept?.join(2_000)
        threads.forEach { if (it !== Thread.currentThread()) it.join(3_000) }
        synchronized(lock) { authenticated = 0; publish() }
    }

    private fun newThread(name: String, body: () -> Unit) =
        Thread(body, "$name-${threadIds.incrementAndGet()}").apply { isDaemon = true }

    private fun publish() {
        val s = SshStatus(
            listening = serverSocket != null, port = serverSocket?.localPort ?: 0, activeConnections = authenticated, lastError = lastError,
            refusedPeers = refusedPeers, lastRefusedPeer = lastRefusedPeer,
        )
        host.onStatus(s)
    }

    private fun acceptLoop(ss: ServerSocket) {
        var failures = 0
        while (!ss.isClosed) {
            val socket = try { ss.accept().also { failures = 0 } } catch (e: IOException) {
                // EMFILE and friends are transient: log, back off, keep serving; only stop() ends the loop.
                if (ss.isClosed || synchronized(lock) { stopped }) break
                failures++
                synchronized(lock) { lastError = "accept failed: ${e.message}"; publish() }
                log.log(AgentLogger.Level.WARN, "ssh accept failed (#$failures), retrying", e)
                try { Thread.sleep(minOf(1_000L, 50L shl minOf(failures, 5))) } catch (i: InterruptedException) { break }
                continue
            }
            try { admit(socket) } catch (e: Exception) {
                log.log(AgentLogger.Level.WARN, "ssh: dropping a connection that could not be set up", e)
                try { socket.close() } catch (c: IOException) { }
            }
        }
    }

    /**
     * Starts a connection thread for an accepted socket, unless the peer filter refuses the peer or the pending
     * (unauthenticated) budget has no room for it, see [SshServerConfig.maxUnauthenticated].
     */
    private fun admit(socket: Socket) {
        val remote = socket.inetAddress
        if (!cfg.peerFilter.accept(socket.localAddress, remote)) { refuse(socket); return }
        val key = PeerFilter.addressKey(remote)
        val conn = SshServerConnection(
            socket = socket, hostKey = hostKey, authorizedKeys = config.parsedHubKeys,
            serverVersion = "SSH-2.0-beszel_${config.agentVersion}",
            idleTimeoutMs = cfg.idleTimeoutMs, loginTimeoutMs = cfg.loginTimeoutMs, log = log,
            threadFactory = { n, r -> newThread(n) { r.run() } },
            handler = ::serve,
            onAuthenticated = {
                synchronized(lock) {
                    if (authenticated >= cfg.maxConnections) false else { authenticated++; publish(); true }
                }
            },
            maxPacketsPerKey = maxPacketsPerKey,
        )
        val accepted = synchronized(lock) {
            if (stopped) return@synchronized false
            val pending = connections.entries.filter { !it.key.authenticated }
            val perAddress = HashMap<String, Int>()
            for (p in pending) perAddress[p.value] = (perAddress[p.value] ?: 0) + 1
            val mine = perAddress[key] ?: 0
            when {
                mine >= cfg.maxUnauthenticatedPerAddress -> false
                pending.size < cfg.maxUnauthenticated -> true
                else -> {
                    // Budget full: take a slot from the address holding the most (its oldest connection), but only from
                    // one holding more than the newcomer's address does, so equals never knock each other out.
                    val top = perAddress.values.maxOrNull() ?: 0
                    if (top <= mine) false else {
                        val victim = pending.first { perAddress[it.value] == top }
                        // A victim that authenticated in the meantime is left alone; its slot is no longer pending anyway.
                        if (victim.key.evictIfUnauthenticated()) {
                            connections.remove(victim.key)
                            log.log(AgentLogger.Level.DEBUG, "ssh: pending budget full, dropped the oldest pending connection from ${victim.value} for $key", null)
                        }
                        true
                    }
                }
            }.also { if (it) connections[conn] = key }
        }
        if (!accepted) { conn.close(); return }
        val t = newThread("beszel-ssh-conn") {
            try { conn.run() } finally {
                synchronized(lock) {
                    connections.remove(conn); connectionThreads.remove(Thread.currentThread())
                    if (conn.authenticated) authenticated--
                    publish()
                }
            }
        }
        synchronized(lock) { connectionThreads.add(t) }
        try { t.start() } catch (e: Throwable) {
            synchronized(lock) { connections.remove(conn); connectionThreads.remove(t) }
            conn.close(); throw if (e is Exception) e else RuntimeException(e)
        }
    }

    /**
     * Closes a socket the peer filter refused, without a byte of SSH. Logs and publishes at most once per second; the
     * status is updated before the socket closes, so whoever sees the close also sees the refusal counted.
     */
    private fun refuse(socket: Socket) {
        val who = socket.inetAddress?.hostAddress ?: "?"
        try {
            synchronized(lock) {
                refusedPeers++; lastRefusedPeer = who
                val now = System.nanoTime()
                if (lastRefusalReportNanos == 0L || now - lastRefusalReportNanos >= 1_000_000_000L) {
                    lastRefusalReportNanos = now
                    log.log(AgentLogger.Level.WARN, "ssh: refused a connection from $who (peer filter ${cfg.peerFilter}; $refusedPeers refused so far)", null)
                    publish()
                }
            }
        } finally {
            try { socket.close() } catch (e: IOException) { }
        }
    }

    // ------------------------------------------------------------------------------------------------ sessions

    private fun serve(s: ShellSession) {
        val hubVersion = parseVersion(s.clientVersion.substringAfter('_', ""))
        if (compare(hubVersion, MIN_AGENT_RESPONSE) < 0) { serveOneShot(s, hubVersion); return }

        val bytes = s.readStdin(cfg.idleTimeoutMs) { b ->
            try { CborReader.completeItemLength(b, b.size) >= 0 } catch (e: Exception) { true }
        }
        val req = try { HubRequest.parse(bytes) } catch (e: Exception) {
            log.log(AgentLogger.Level.DEBUG, "ssh: unparsable request, answering with the one-shot payload: ${e.message}", null)
            serveOneShot(s, hubVersion); return
        }
        val reply = if (req.action == Action.CHECK_FINGERPRINT) Reply.Error("unsupported action") else core.handle(req, ConnectionType.SSH)
        s.write(ReplyEncoder.encode(reply, id = null, wrap = true))
        s.exit(0)
        if (req.action != Action.CHECK_FINGERPRINT) host.onRequestServed(req.action)
    }

    /** A legacy hub never sends a request: the session is the payload (agent/server.go handleLegacyStats). */
    private fun serveOneShot(s: ShellSession, hubVersion: IntArray) {
        if (compare(hubVersion, MIN_CBOR) < 0) {
            log.log(AgentLogger.Level.WARN, "ssh: hub ${s.clientVersion} needs the JSON payload, which this agent does not implement", null)
            s.exit(1); return
        }
        val reply = core.handle(HubRequest(Action.GET_DATA, null, null), ConnectionType.SSH)
        s.write(ReplyEncoder.encode(reply, id = null, wrap = false))
        s.exit(0)
        host.onRequestServed(Action.GET_DATA)
    }

    companion object {
        private val MIN_CBOR = intArrayOf(0, 12, 0)
        private val MIN_AGENT_RESPONSE = intArrayOf(0, 13, 0)

        /** "0.21.2" -> [0,21,2]; pre-release/build suffixes are ignored; anything unparsable is 0.0.0 like Go's zero value. */
        internal fun parseVersion(text: String): IntArray {
            val core = text.substringBefore('-').substringBefore('+').split('.')
            if (core.size != 3) return intArrayOf(0, 0, 0)
            return IntArray(3) { core[it].toIntOrNull() ?: return intArrayOf(0, 0, 0) }
        }

        internal fun compare(a: IntArray, b: IntArray): Int {
            for (i in 0 until 3) if (a[i] != b[i]) return a[i].compareTo(b[i])
            return 0
        }
    }
}
