package dev.beszel.core

import dev.beszel.core.crypto.HubVerifier
import dev.beszel.core.proto.Action
import dev.beszel.core.proto.AgentCore
import dev.beszel.core.proto.Fingerprint
import dev.beszel.core.ssh.SshAgentServer
import dev.beszel.core.wire.RateBaseline
import dev.beszel.core.ws.HttpClients
import dev.beszel.core.ws.SessionHost
import dev.beszel.core.ws.SessionOutcome
import dev.beszel.core.ws.WsSession
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Beszel agent for a device that implements [StatsProvider].
 *
 * Two mutually exclusive ways to run it (one [BeszelAgent] object, one mode at a time):
 *  - ALWAYS_ON: [start] launches a supervised connection loop that reconnects forever (exponential backoff + jitter)
 *    until [stop]. Optionally also runs the EXPERIMENTAL SSH server ([AgentConfig.experimentalSshServer]).
 *  - SLEEPY: [runWindow] blocks the calling thread for one bounded "awake window": connect, serve the hub's requests,
 *    disconnect, return a [WindowResult]. Never call it on the Android main thread.
 *
 * All methods may be called from any thread. [stop] is idempotent and safe to call from listener callbacks.
 */
class BeszelAgent(
    private val config: AgentConfig,
    private val provider: StatsProvider,
    private val listener: AgentListener = AgentListener.NONE,
) {
    private val log = config.safeLogger
    private val statusLock = Any()
    @Volatile private var current = AgentStatus()
    private val core = AgentCore(config, provider, onGetDataServed = {})
    private val verifier = HubVerifier(config.parsedHubKeys)
    private val random = Random()
    /** Test seam: builds the HTTP stack for a window / start(). */
    internal var httpClientsFactory: (AgentConfig) -> HttpClients = ::HttpClients

    // lifecycle state, guarded by `lifecycle`
    private val lifecycle = Any()
    private var supervisor: Thread? = null
    private var http: HttpClients? = null
    private var activeSession: WsSession? = null
    private var ssh: SshAgentServer? = null
    private var stopRequested = false
    private var windowActive = false
    private var skipBackoffOnce = false
    private val wake = Semaphore(0)
    private val windowMonitor = Object()

    // Status events are delivered in order on one short-lived thread (it exits 2 s after the last event).
    private val eventThreads = AtomicInteger()
    private val events = ThreadPoolExecutor(
        1, 1, 2, TimeUnit.SECONDS, LinkedBlockingQueue(),
        ThreadFactory { r -> Thread(r, "beszel-events-${eventThreads.incrementAndGet()}").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    /** Latest status snapshot. */
    val status: AgentStatus get() = current

    /** Rate baseline (network/disk counters) to persist and pass to [seedBaseline] after a process restart (SLEEPY). */
    fun rateBaseline(): RateBaseline? = core.baseline()
    fun seedBaseline(b: RateBaseline) = core.seedBaseline(b)

    // ------------------------------------------------------------------------------------------------ ALWAYS_ON

    /** Starts the supervised connection loop (and the SSH server if configured). Returns immediately. */
    fun start() {
        synchronized(lifecycle) {
            check(!windowActive) { "an awake window is running" }
            if (supervisor != null) return
            stopRequested = false
            http = if (config.hubUrl != null) httpClientsFactory(config) else null
            update { copy(running = true) }
            config.experimentalSshServer?.let { cfg ->
                val server = SshAgentServer(config, cfg, core, object : SshAgentServer.Host {
                    override fun onStatus(s: SshStatus) = update { copy(ssh = s) }
                    override fun onRequestServed(action: Int) = noteServed(action)
                })
                ssh = server
                server.start()
            }
            supervisor = Thread({ supervise() }, "beszel-agent-supervisor").apply { isDaemon = true; start() }
        }
    }

    /**
     * Stops everything started by [start]: closes the hub connection gracefully, stops the SSH server, joins the
     * threads (up to [timeoutMs]) and releases the HTTP stack. Also aborts a running [runWindow].
     */
    fun stop(timeoutMs: Long = 5_000) {
        val sup: Thread?
        synchronized(lifecycle) {
            stopRequested = true
            sup = supervisor
            activeSession?.close("agent stopping")
            ssh?.stop()
            wake.release()
        }
        synchronized(windowMonitor) { windowMonitor.notifyAll() }
        if (sup != null && sup !== Thread.currentThread()) {
            sup.join(timeoutMs)
            if (sup.isAlive) {
                activeSession?.cancel()
                sup.interrupt()
                sup.join(1_000)
            }
        }
        synchronized(lifecycle) {
            if (supervisor === sup) { supervisor = null; http?.shutdown(); http = null; ssh = null }
        }
        update { copy(running = false, state = ConnectionState.DISCONNECTED, nextAttemptInMs = 0, ssh = null) }
    }

    /**
     * Tell the agent the network changed (ConnectivityManager callback): drops the current connection, which is
     * probably dead, and reconnects immediately (skipping the backoff delay once).
     */
    fun networkChanged() {
        synchronized(lifecycle) {
            if (supervisor == null) return
            skipBackoffOnce = true
            activeSession?.cancel()
            wake.release()
        }
    }

    private fun supervise() {
        var attempt = 0
        try {
            val fingerprint = Fingerprint.loadOrCreate(config.dataDir, core.deviceInfo(), config.fingerprintSeed)
            if (config.hubUrl == null) { return } // SSH-only: nothing to supervise; SSH server runs on its own threads
            while (!stopped()) {
                val outcome = runOneSession(fingerprint, stableHost) ?: break
                if (stopped()) break
                val stable = outcome.verified && outcome.livedMs >= STABLE_CONNECTION_MS
                attempt = if (stable) 0 else attempt + 1
                val auth = outcome.kind == SessionOutcome.Kind.AUTH_FAILED
                var delay = config.backoff.delayMs(maxOf(attempt - 1, 0), random, auth)
                synchronized(lifecycle) { if (skipBackoffOnce) { skipBackoffOnce = false; delay = 0; attempt = 0 } }
                outcome.message?.let { msg -> update { copy(lastError = config.scrub(msg), lastErrorAtMs = System.currentTimeMillis()) } }
                log.log(AgentLogger.Level.INFO, "connection ended (${outcome.kind}${outcome.message?.let { ": $it" } ?: ""}); retry in $delay ms", null)
                if (delay > 0) {
                    update { copy(nextAttemptInMs = delay) }
                    wake.drainPermits()
                    wake.tryAcquire(delay, TimeUnit.MILLISECONDS)
                    update { copy(nextAttemptInMs = 0) }
                }
            }
        } catch (e: InterruptedException) {
            // stop() interrupted us
        } catch (e: Throwable) {
            log.log(AgentLogger.Level.ERROR, "supervisor crashed", e)
            update { copy(lastError = config.scrub("supervisor crashed: ${e.message}"), lastErrorAtMs = System.currentTimeMillis()) }
        } finally {
            update { copy(state = ConnectionState.DISCONNECTED) }
        }
    }

    private val stableHost = object : SessionHost {
        override fun onState(state: ConnectionState) {
            update {
                when (state) {
                    ConnectionState.CONNECTED -> copy(state = state, connectedSinceMs = System.currentTimeMillis(), verifiedConnections = verifiedConnections + 1)
                    ConnectionState.DISCONNECTED -> copy(state = state, connectedSinceMs = null)
                    else -> copy(state = state)
                }
            }
        }
        override fun onRequestServed(action: Int) = noteServed(action)
    }

    private fun stopped() = synchronized(lifecycle) { stopRequested }

    private fun runOneSession(fingerprint: String, host: SessionHost): SessionOutcome? {
        val s: WsSession
        synchronized(lifecycle) {
            if (stopRequested) return null
            val clients = http!!
            s = WsSession(config, core, verifier, fingerprint, clients.client, host, sshPort = { ssh?.boundPort }, onVerified = clients.readLimit::liftLatest)
            activeSession = s
        }
        update { copy(connectAttempts = connectAttempts + 1) }
        try {
            s.start()
            while (!s.await(1_000)) { /* the session ends via close/cancel/failure */ }
            return s.outcome()
        } finally {
            synchronized(lifecycle) { if (activeSession === s) activeSession = null }
        }
    }

    // ---------------------------------------------------------------------------------------------------- SLEEPY

    /**
     * One awake window: connect, wait for the hub's requests, answer them, disconnect. Blocks the caller for at most
     * about [WindowOptions.maxDurationMs]. Creates and releases its own HTTP stack; leaves no threads behind.
     *
     * Hub behaviour this relies on (hub/systems/system.go, StartUpdater): right after the signed-challenge exchange the
     * hub issues the first GetData (with IncludeDetails) immediately; the next scheduled one comes 30-57 s later (and
     * then every 60 s); SMART / ZFS / monitor-sync side requests follow the first GetData within milliseconds.
     * After the socket closes the hub marks the system `down` ~5 s later, so a SLEEPY system shows as down between
     * windows (see docs/CORE_API.md).
     */
    fun runWindow(options: WindowOptions = WindowOptions()): WindowResult {
        check(config.hubUrl != null) { "SLEEPY windows need a hubUrl" }
        val clients: HttpClients
        synchronized(lifecycle) {
            check(supervisor == null) { "start() is active; stop() it before running a window" }
            check(!windowActive) { "another window is running" }
            windowActive = true
            stopRequested = false
            // Built after the flag is set but guarded: a failure here must not leave the agent "busy" forever.
            clients = try { httpClientsFactory(config) } catch (e: Exception) {
                windowActive = false
                val msg = config.scrub("${e.javaClass.simpleName}: ${e.message}")
                update { copy(lastError = msg, lastErrorAtMs = System.currentTimeMillis()) }
                return WindowResult(WindowEnd.CONNECT_FAILED, 0, 0, 0, msg)
            }
            http = clients
        }
        val t0 = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - t0) / 1_000_000
        var dataServed = 0
        var totalServed = 0
        var lastRequestAtMs = 0L
        var session: WsSession? = null
        update { copy(running = true, connectAttempts = connectAttempts + 1) }
        try {
            val fingerprint = Fingerprint.loadOrCreate(config.dataDir, core.deviceInfo(), config.fingerprintSeed)
            val host = object : SessionHost {
                override fun onState(state: ConnectionState) {
                    stableHost.onState(state)
                    synchronized(windowMonitor) { windowMonitor.notifyAll() }
                }
                override fun onRequestServed(action: Int) {
                    noteServed(action)
                    synchronized(windowMonitor) {
                        totalServed++
                        if (action == Action.GET_DATA) dataServed++
                        lastRequestAtMs = elapsedMs()
                        windowMonitor.notifyAll()
                    }
                }
            }
            val s = WsSession(config, core, verifier, fingerprint, clients.client, host, sshPort = { ssh?.boundPort }, onVerified = clients.readLimit::liftLatest)
            session = s
            synchronized(lifecycle) { activeSession = s }
            s.start()

            var decided: WindowEnd? = null
            synchronized(windowMonitor) {
                while (decided == null) {
                    val now = elapsedMs()
                    val cancelled = synchronized(lifecycle) { stopRequested }
                    val enough = dataServed >= options.minDataRequests
                    decided = when {
                        cancelled -> WindowEnd.CANCELLED
                        s.outcome() != null -> null // handled below
                        enough && now - lastRequestAtMs >= options.lingerAfterLastRequestMs -> WindowEnd.SERVED
                        now >= options.maxDurationMs -> if (enough) WindowEnd.SERVED else WindowEnd.TIMEOUT
                        else -> null
                    }
                    if (decided != null || s.outcome() != null) break
                    var waitMs = options.maxDurationMs - now
                    if (enough) waitMs = minOf(waitMs, options.lingerAfterLastRequestMs - (now - lastRequestAtMs))
                    windowMonitor.wait(waitMs.coerceIn(1, 1_000))
                }
            }

            val ended = s.outcome()
            val end: WindowEnd
            var error: String? = null
            if (decided != null) {
                end = decided!!
                // we end it: graceful close, hard cancel if the hub does not answer
                s.close("window done")
                if (!s.await(1_500)) s.cancel()
            } else {
                val o = ended!!
                error = o.message?.let { config.scrub(it) }
                end = when (o.kind) {
                    SessionOutcome.Kind.CONNECT_FAILED -> WindowEnd.CONNECT_FAILED
                    SessionOutcome.Kind.AUTH_FAILED -> WindowEnd.AUTH_FAILED
                    SessionOutcome.Kind.LOST -> if (dataServed >= options.minDataRequests) WindowEnd.SERVED else WindowEnd.CONNECTION_LOST
                    SessionOutcome.Kind.LOCAL_CLOSE -> WindowEnd.CANCELLED
                }
            }
            if (error != null) update { copy(lastError = error, lastErrorAtMs = System.currentTimeMillis()) }
            return WindowResult(end, dataServed, totalServed, elapsedMs(), error)
        } catch (e: Exception) {
            val msg = config.scrub("${e.javaClass.simpleName}: ${e.message}")
            log.log(AgentLogger.Level.ERROR, "window failed", e)
            update { copy(lastError = msg, lastErrorAtMs = System.currentTimeMillis()) }
            session?.cancel()
            return WindowResult(WindowEnd.CONNECT_FAILED, dataServed, totalServed, elapsedMs(), msg)
        } finally {
            session?.cancel()
            synchronized(lifecycle) {
                activeSession = null
                windowActive = false
                clients.shutdown()
                if (http === clients) http = null
            }
            update { copy(running = false, state = ConnectionState.DISCONNECTED, connectedSinceMs = null) }
        }
    }

    // -------------------------------------------------------------------------------------------------- plumbing

    private fun noteServed(action: Int) {
        val now = System.currentTimeMillis()
        update {
            if (action == Action.GET_DATA) copy(requestsServed = requestsServed + 1, dataRequestsServed = dataRequestsServed + 1, lastDataServedAtMs = now)
            else copy(requestsServed = requestsServed + 1)
        }
    }

    private fun update(f: AgentStatus.() -> AgentStatus) {
        val snapshot: AgentStatus
        synchronized(statusLock) { snapshot = current.f(); current = snapshot }
        try {
            events.execute {
                try { listener.onStatusChanged(snapshot) } catch (e: Throwable) { log.log(AgentLogger.Level.ERROR, "listener threw", e) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) { /* not reachable: executor is never shut down */ }
    }

    private companion object {
        /** A connection that lived at least this long counts as healthy: the backoff restarts from the initial delay. */
        const val STABLE_CONNECTION_MS = 20_000L
    }
}
