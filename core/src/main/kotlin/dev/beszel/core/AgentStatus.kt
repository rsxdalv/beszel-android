package dev.beszel.core

enum class ConnectionState {
    /** No WebSocket to the hub (not started, backing off, or stopped). */
    DISCONNECTED,
    /** TCP/TLS/HTTP upgrade in progress. */
    CONNECTING,
    /** Socket is open, waiting for / checking the hub's signed challenge (hub not yet trusted, nothing is served). */
    VERIFYING,
    /** Hub verified; requests are served. */
    CONNECTED,
}

/** Hub -> agent SSH server state (EXPERIMENTAL feature). */
data class SshStatus(
    val listening: Boolean = false,
    val port: Int = 0,
    /** Authenticated hub connections currently open. */
    val activeConnections: Int = 0,
    val lastError: String? = null,
    /**
     * Connections closed unanswered because [SshServerConfig.peerFilter] refused the peer (since the listener started).
     * Published at most once per second, so during a burst the latest count can show only with the next status change.
     */
    val refusedPeers: Int = 0,
    /** Address of the most recently refused peer, so a user can tell their own hub from internet noise. */
    val lastRefusedPeer: String? = null,
)

/** Immutable snapshot of what the agent is doing; delivered to [AgentListener] and available via [BeszelAgent.status]. */
data class AgentStatus(
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    /** Most recent failure (kept after reconnecting; see [lastErrorAtMs]). */
    val lastError: String? = null,
    val lastErrorAtMs: Long? = null,
    /** All hub requests answered over every transport (GetData, GetSmartData, ...). */
    val requestsServed: Long = 0,
    /** GetData requests answered (these are the ones that produce stats in the hub). */
    val dataRequestsServed: Long = 0,
    val lastDataServedAtMs: Long? = null,
    val connectedSinceMs: Long? = null,
    /** WebSocket connection attempts started / successfully verified since the agent object was created. */
    val connectAttempts: Long = 0,
    val verifiedConnections: Long = 0,
    /** True while the ALWAYS_ON supervisor loop is active (between start() and stop()). */
    val running: Boolean = false,
    /** Wait before the next reconnect attempt, 0 if not backing off. */
    val nextAttemptInMs: Long = 0,
    val ssh: SshStatus? = null,
)

/** Callbacks run on internal threads, briefly; post to your own thread/looper before touching UI. */
fun interface AgentListener {
    fun onStatusChanged(status: AgentStatus)

    companion object { val NONE = AgentListener { } }
}

/** Why a SLEEPY awake window ended. */
enum class WindowEnd {
    /** The required number of GetData requests were answered and the linger time passed. */
    SERVED,
    /** `maxDuration` elapsed first (the hub may still have been connected). Counters show what was served. */
    TIMEOUT,
    /** Could not reach/upgrade/verify the hub (DNS, TCP, TLS, HTTP errors other than auth, no challenge). */
    CONNECT_FAILED,
    /** Hub or token rejected: HTTP 401/403, bad hub signature (wrong key), fingerprint mismatch. Retrying will not help. */
    AUTH_FAILED,
    /** Verified connection dropped before enough requests were served. */
    CONNECTION_LOST,
    /** [BeszelAgent.stop] / cancel was called. */
    CANCELLED,
}

data class WindowOptions(
    /** Hard cap for the whole window including connecting. */
    val maxDurationMs: Long = 90_000,
    /** After the last answered request, keep the socket open this long so follow-up requests (SMART/ZFS/monitor sync that the hub sends right after the first poll) are answered. */
    val lingerAfterLastRequestMs: Long = 3_000,
    /** Number of GetData requests that must be answered for [WindowEnd.SERVED]. The hub sends the first one immediately after verification and the next one 30-57 s later. */
    val minDataRequests: Int = 1,
) {
    init { require(maxDurationMs > 0 && lingerAfterLastRequestMs >= 0 && minDataRequests >= 1) }
}

data class WindowResult(
    val end: WindowEnd,
    val dataRequestsServed: Int,
    val requestsServed: Int,
    val durationMs: Long,
    /** Human readable detail for failures (never contains the token). */
    val error: String? = null,
) {
    val ok: Boolean get() = end == WindowEnd.SERVED
}
