package dev.beszel.agent.collect

import android.content.Context
import android.os.Environment
import dev.beszel.core.BatteryReading
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.DiskUsage
import dev.beszel.core.NetIfaceCounters
import dev.beszel.core.StatsProvider
import java.io.File

/** Knobs and test seams. Defaults are what production uses. */
data class CollectorConfig(
    val procRoot: String = "/proc",
    val sysRoot: String = "/sys",
    val clock: CollectorClock = CollectorClock.System,
    val textReader: TextReader = TextReader.Default,
    val trafficSource: TrafficSource = TrafficSource.System,
    val buildFacts: BuildFacts? = null,
    /**
     * One-time blocking window (ms) used only when /proc/stat IS readable and there is no previous reading
     * (first sample of the process). 0 = never block; the first CPU reading is then reported unavailable.
     * Irrelevant on stock Android, where /proc/stat is blocked and the cpufreq estimate needs no delta.
     */
    val cpuWarmupWindowMs: Long = 200,
    /** true: network reported as "mobile" + "non-mobile" when only TrafficStats is available; false: one "total". */
    val splitMobileTraffic: Boolean = false,
    val includeExtraVolumes: Boolean = true,
    val dataDir: () -> File = { Environment.getDataDirectory() },
    val thermalBudgetMs: Long = 60,
    val appCpuTimeMs: () -> Long = { android.os.Process.getElapsedCpuTime() },
)

/**
 * [StatsProvider] backed by whatever a normal (non-root) Android app is allowed to read. Pull-based: no threads,
 * no wakelocks, no registered receivers; each `sample()` does a handful of small reads (target < 100 ms; the only
 * exception is the optional one-time CPU warm-up described on [CollectorConfig.cpuWarmupWindowMs]).
 *
 * Every metric has a fallback chain and failure never propagates: an unreadable metric is null/empty in the snapshot
 * (CPU: 0.0) and [diagnostics] says which source produced each value or why none did. See docs/COLLECTORS.md.
 *
 * `sample()` and `deviceInfo()` are synchronised; call from one logical caller at a time.
 */
class AndroidStatsProvider(context: Context, private val config: CollectorConfig = CollectorConfig()) : StatsProvider {
    private val ctx: Context = context.applicationContext ?: context
    private val files = SafeFiles(config.procRoot, config.sysRoot, config.textReader)
    private val clock = config.clock

    private val cpu = CpuCollector(files, clock, config.cpuWarmupWindowMs, config.appCpuTimeMs)
    private val memory = MemoryCollector(files, ctx)
    private val disk = DiskCollector(files, ctx, config.dataDir, config.includeExtraVolumes)
    private val network = NetworkCollector(files, config.trafficSource, config.splitMobileTraffic)
    private val battery = BatteryCollector(ctx)
    private val thermal = ThermalCollector(files, clock, config.thermalBudgetMs)
    private val uptime = UptimeCollector(clock)
    private val loadAvg = LoadAvgCollector(files)
    private val wifi = WifiCollector(ctx)
    private val info = DeviceInfoCollector(ctx, files, memory, config.buildFacts ?: BuildFacts())

    @Volatile
    private var lastDiagnostics = CollectorDiagnostics()

    private var cachedInfo: DeviceInfo? = null

    /** Provenance of the most recent `sample()`; empty before the first one. Safe to read from any thread. */
    val diagnostics: CollectorDiagnostics get() = lastDiagnostics

    @Synchronized
    override fun deviceInfo(): DeviceInfo = cachedInfo ?: info.collect().also { cachedInfo = it }

    @Synchronized
    override fun sample(): DeviceSnapshot {
        val diag = LinkedHashMap<Metric, MetricDiagnostic>()
        fun <T> take(r: Reading<T>?): T? {
            if (r != null) diag[r.diagnostic.metric] = r.diagnostic
            return r?.value
        }

        val cpuS = safe { cpu.sample() }
        val cpuPct = take(cpuS?.overall)
        val perCore = take(cpuS?.perCore)
        val mem = safe { memory.sample() }
        val memV = take(mem?.memory)
        mem?.let { diag[Metric.SWAP] = it.swap }
        val diskS = safe { disk.sample() }
        val disks: List<DiskUsage> = take(diskS?.disks) ?: emptyList()
        diskS?.let { diag[Metric.DISK_IO] = it.io }
        val net: List<NetIfaceCounters> = take(safe { network.sample() }) ?: emptyList()
        val bat: BatteryReading? = take(safe { battery.sample() })
        val temps: Map<String, Double> = take(safe { thermal.sample(bat?.temperatureC) }) ?: emptyMap()
        val up = take(safe { uptime.sample() }) ?: 0L
        val load = take(safe { loadAvg.sample() })
        val wifiRssi: Map<String, Int> = take(safe { wifi.sample() }) ?: emptyMap()

        for (m in Metric.values()) {
            if (m !in diag) diag[m] = MetricDiagnostic(m, Source.NONE, false, note = "collector failed unexpectedly")
        }
        val now = clock.wallMs()
        lastDiagnostics = CollectorDiagnostics(now, diag, safe { thermalStatusName(ctx) }, cpuS?.appCpuPercent)

        return DeviceSnapshot(
            timestampMs = now,
            uptimeSeconds = up,
            cpuPercent = cpuPct ?: 0.0,
            cpuPerCore = perCore,
            loadAvg = load,
            memTotalBytes = memV?.totalBytes ?: 0,
            memUsedBytes = memV?.usedBytes ?: 0,
            memBuffCacheBytes = memV?.buffCacheBytes ?: 0,
            swapTotalBytes = memV?.swapTotalBytes ?: 0,
            swapUsedBytes = memV?.swapUsedBytes ?: 0,
            disks = disks,
            network = net,
            temperaturesC = temps,
            battery = bat,
            wifiRssiDbm = wifiRssi,
        )
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        null
    }
}
