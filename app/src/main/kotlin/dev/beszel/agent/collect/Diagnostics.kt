package dev.beszel.agent.collect

/** The metric families we report on; keys of [CollectorDiagnostics.metrics]. */
enum class Metric { CPU, CPU_PER_CORE, MEMORY, SWAP, DISK, DISK_IO, NETWORK, BATTERY, TEMPERATURE, UPTIME, LOAD_AVERAGE, WIFI_RSSI }

/** Where a value actually came from. [label] is human-readable for the UI. */
enum class Source(val label: String) {
    NONE("not available"),
    PROC_STAT("/proc/stat"),
    CPUFREQ_ESTIMATE("CPU frequency"),
    PROC_MEMINFO("/proc/meminfo"),
    ACTIVITY_MANAGER("ActivityManager.MemoryInfo"),
    STATFS("StatFs"),
    PROC_DISKSTATS("/proc/diskstats"),
    SYS_BLOCK_STAT("/sys/block/*/stat"),
    PROC_NET_DEV("/proc/net/dev"),
    SYS_CLASS_NET("/sys/class/net"),
    TRAFFIC_STATS("TrafficStats"),
    BATTERY_BROADCAST("ACTION_BATTERY_CHANGED"),
    THERMAL_ZONES("/sys/class/thermal"),
    BATTERY_TEMPERATURE("battery temperature"),
    ELAPSED_REALTIME("SystemClock.elapsedRealtime"),
    PROC_LOADAVG("/proc/loadavg"),
    WIFI_NETWORK_CAPABILITIES("NetworkCapabilities.transportInfo"),
    WIFI_MANAGER("WifiManager.connectionInfo"),
}

/**
 * Provenance of one metric in the latest sample.
 *
 * @property available true if a real reading backs the value in the snapshot. When false the snapshot
 *   carries null/empty (or, for the non-nullable `cpuPercent`, 0.0) and the value must not be shown as a measurement.
 * @property estimated true if the value is a proxy (e.g. CPU from clock frequency), not the real quantity.
 * @property tried why earlier sources in the chain were skipped (for a "why is this missing" screen).
 */
data class MetricDiagnostic(
    val metric: Metric,
    val source: Source,
    val available: Boolean,
    val estimated: Boolean = false,
    val note: String? = null,
    val tried: List<String> = emptyList(),
) {
    /** e.g. "/proc/meminfo", "estimated from CPU frequency", "not available (reason)". */
    fun describe(): String = when {
        !available -> "not available" + (note?.let { " ($it)" } ?: "")
        estimated -> "estimated from ${source.label}"
        else -> source.label
    }
}

/** Result of one collector: the value (null when unavailable) plus its provenance. */
class Reading<out T>(val value: T?, val diagnostic: MetricDiagnostic)

/**
 * What the last `sample()` could and could not read, for the UI ("CPU: estimated from CPU frequency").
 * Extra facts that have no slot in [dev.beszel.core.DeviceSnapshot] live here too.
 */
data class CollectorDiagnostics(
    val sampledAtMs: Long = 0,
    val metrics: Map<Metric, MetricDiagnostic> = emptyMap(),
    /** PowerManager thermal status name (NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN); null on API < 29. NOT a temperature. */
    val thermalStatus: String? = null,
    /** CPU used by THIS app since the previous sample, % of whole-device capacity; null on first sample. */
    val appCpuPercent: Double? = null,
) {
    operator fun get(metric: Metric): MetricDiagnostic? = metrics[metric]
}
