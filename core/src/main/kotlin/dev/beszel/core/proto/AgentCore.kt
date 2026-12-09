package dev.beszel.core.proto

import dev.beszel.core.AgentConfig
import dev.beszel.core.AgentLogger
import dev.beszel.core.DeviceInfo
import dev.beszel.core.StatsProvider
import dev.beszel.core.cbor.asList
import dev.beszel.core.cbor.asMap
import dev.beszel.core.cbor.longAt
import dev.beszel.core.wire.SnapshotMapper
import dev.beszel.core.wire.WireCombinedData

/**
 * Transport independent request handling: turns a verified [HubRequest] into a [Reply]. Shared by the WebSocket and
 * SSH transports so both behave like `agent/handlers.go`. Thread-safe; sampling is serialised.
 */
class AgentCore(
    private val config: AgentConfig,
    private val provider: StatsProvider,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onGetDataServed: () -> Unit = {},
) {
    private val log = config.safeLogger
    private val lock = Any()
    private val mapper = SnapshotMapper(config.agentVersion)
    private var info: DeviceInfo? = null
    private var detailsDirty = true
    private val cache = HashMap<Int, CacheNode>()

    private class CacheNode(val data: WireCombinedData, val atNanos: Long)

    fun deviceInfo(): DeviceInfo = synchronized(lock) { info ?: provider.deviceInfo().also { info = it } }

    /** Restores rate baselines persisted by a previous process (SLEEPY). */
    fun seedBaseline(b: dev.beszel.core.wire.RateBaseline) = synchronized(lock) { mapper.seed(b) }
    fun baseline() = synchronized(lock) { mapper.currentBaseline() }

    /**
     * `Agent.gatherStats`: serves a cached result if it is younger than half of `CacheTimeMs` (like the Go agent),
     * otherwise samples the provider. Details are attached for the default 60 s interval when requested or never sent yet.
     */
    fun gatherStats(options: DataRequestOptions, connectionType: Int): WireCombinedData = synchronized(lock) {
        val now = nanoTime()
        val cached = cache[options.cacheTimeMs]
        val base = if (cached != null && now - cached.atNanos < options.cacheTimeMs / 2L * 1_000_000L) {
            cached.data
        } else {
            val dev = info ?: provider.deviceInfo().also { info = it }
            val snap = provider.sample()
            mapper.map(dev, snap, options.cacheTimeMs, connectionType, includeDetails = false).also {
                cache[options.cacheTimeMs] = CacheNode(it, now)
            }
        }
        val wantDetails = options.cacheTimeMs == DataRequestOptions.DEFAULT_CACHE_TIME_MS &&
            (options.includeDetails || detailsDirty)
        // The cache holds neither details nor the transport: both are applied to a copy (the real agent does the same).
        val out = base.copy(
            info = base.info.copy(connectionType = connectionType),
            details = if (wantDetails) mapper.details(info!!) else null,
        )
        if (wantDetails) detailsDirty = false
        out
    }

    /**
     * Handles every action except CheckFingerprint (transport specific, needs the connection's verification state).
     * Never throws; failures become [Reply.Error] so the hub gets an answer instead of a 5 s timeout.
     */
    fun handle(req: HubRequest, connectionType: Int): Reply = try {
        when (req.action) {
            Action.GET_DATA -> {
                val data = gatherStats(DataRequestOptions.fromTree(req.data), connectionType)
                onGetDataServed()
                Reply.Data(data)
            }
            // Features a phone does not have. The Go agent answers these the same way when the feature is absent
            // (agent/handlers.go: dockerManager == nil, smartManager == nil, storagePoolManager == nil, ...).
            Action.GET_CONTAINER_LOGS, Action.GET_CONTAINER_INFO -> Reply.Text("")
            Action.GET_SMART_DATA -> Reply.SmartEmpty
            Action.GET_ZFS_DATA -> Reply.Generic(ReplyEncoder.nullValue())
            Action.GET_PACKAGE_UPDATES -> Reply.Generic(ReplyEncoder.emptyPackageUpdates())
            Action.GET_SYSTEMD_INFO, Action.GET_SYSTEMD_LOGS -> Reply.Error("unsupported operation")
            Action.SYNC_NETWORK_MONITORS -> syncNetworkMonitors(req)
            else -> Reply.Error("unknown action: ${req.action}")
        }
    } catch (e: Exception) {
        log.log(AgentLogger.Level.WARN, "request action=${req.action} failed", e)
        Reply.Error(config.scrub("agent error: ${e.message ?: e.javaClass.simpleName}").take(200))
    }

    /**
     * SyncRequest {0: action (0 replace, 1 upsert, 2 delete), 1: config, 2: configs, 3: runNow}.
     * The phone runs no probes: an empty replace (the hub's normal "no monitors configured" sync) succeeds, anything
     * that would need probing is refused explicitly instead of pretending to monitor.
     */
    private fun syncNetworkMonitors(req: HubRequest): Reply {
        val m = req.data.asMap() ?: return Reply.Error("invalid sync request")
        val action = m.longAt(0) ?: 0L
        val configs = m[2L].asList() ?: emptyList()
        return when {
            action == 0L && configs.isEmpty() -> Reply.Generic(ReplyEncoder.emptySyncResponse())
            action == 2L -> Reply.Generic(ReplyEncoder.emptySyncResponse()) // deleting something we never ran is a no-op
            else -> Reply.Error("network monitors are not supported by this agent")
        }
    }
}
