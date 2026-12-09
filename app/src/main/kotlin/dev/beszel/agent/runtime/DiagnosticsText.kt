package dev.beszel.agent.runtime

import dev.beszel.agent.collect.CollectorDiagnostics
import dev.beszel.agent.collect.Metric

/** Text for the diagnostics section: which source each metric uses ("CPU: estimated from CPU frequency"). */
object DiagnosticsText {
    private val LABEL = mapOf(
        Metric.CPU to "CPU",
        Metric.CPU_PER_CORE to "CPU per core",
        Metric.MEMORY to "Memory",
        Metric.SWAP to "Swap",
        Metric.DISK to "Disk usage",
        Metric.DISK_IO to "Disk I/O",
        Metric.NETWORK to "Network",
        Metric.BATTERY to "Battery",
        Metric.TEMPERATURE to "Temperatures",
        Metric.UPTIME to "Uptime",
        Metric.LOAD_AVERAGE to "Load average",
        Metric.WIFI_RSSI to "Wi-Fi signal",
    )

    /** Hints for the metrics that are commonly blocked on stock Android, appended when the metric is unavailable/estimated. */
    private val WHY = mapOf(
        Metric.CPU to "Android blocks /proc/stat for apps since 8.0",
        Metric.LOAD_AVERAGE to "Android blocks /proc/loadavg for apps",
        Metric.NETWORK to "per-interface counters are blocked for apps",
        Metric.DISK_IO to "/proc/diskstats is blocked for apps",
    )

    fun lines(d: CollectorDiagnostics): List<String> {
        val out = ArrayList<String>()
        for (m in Metric.values()) {
            val md = d[m] ?: continue
            val base = "${LABEL[m] ?: m.name}: ${md.describe()}"
            val hint = WHY[m]?.takeIf { !md.available || md.estimated || md.source.label.let { l -> l == "TrafficStats" } }
            out += if (hint != null) "$base — $hint" else base
        }
        d.thermalStatus?.let { out += "Thermal status: $it" }
        d.appCpuPercent?.let { out += "This app's CPU use: ${"%.1f".format(it)} %" }
        return out
    }
}
