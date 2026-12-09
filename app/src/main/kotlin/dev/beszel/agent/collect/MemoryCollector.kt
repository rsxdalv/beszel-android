package dev.beszel.agent.collect

import android.app.ActivityManager
import android.content.Context

data class MemoryResult(
    val totalBytes: Long,
    val usedBytes: Long,          // total - available
    val buffCacheBytes: Long,     // Buffers + Cached
    val swapTotalBytes: Long,
    val swapUsedBytes: Long,
)

internal object MeminfoParser {
    // 2^63/1024: keeps kB -> bytes conversion from overflowing on garbage.
    private const val MAX_KB = Long.MAX_VALUE / 1024

    /** "Key:   123 kB" lines -> bytes. Lines that do not parse are skipped. */
    fun parse(text: String): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (line in text.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim()
            val rest = line.substring(colon + 1).trim().split(' ', '\t').filter { it.isNotEmpty() }
            val n = rest.getOrNull(0)?.toLongOrNull() ?: continue
            if (n < 0) continue
            val unit = rest.getOrNull(1)?.lowercase()
            val bytes = if (unit == "kb") {
                if (n > MAX_KB) continue
                n * 1024
            } else n // HugePages_Total etc. are plain counts; we never use them
            out[key] = bytes
        }
        return out
    }

    fun toResult(m: Map<String, Long>): MemoryResult? {
        val total = m["MemTotal"]?.takeIf { it > 0 } ?: return null
        val buffers = m["Buffers"] ?: 0
        val cached = m["Cached"] ?: 0
        val available = m["MemAvailable"]
            ?: ((m["MemFree"] ?: return null) + buffers + cached) // kernels < 3.14 have no MemAvailable
        val used = (total - available.coerceIn(0, total))
        val swapTotal = (m["SwapTotal"] ?: 0).coerceAtLeast(0)
        val swapFree = (m["SwapFree"] ?: swapTotal).coerceIn(0, swapTotal)
        return MemoryResult(
            totalBytes = total,
            usedBytes = used,
            buffCacheBytes = (buffers + cached).coerceIn(0, total),
            swapTotalBytes = swapTotal,
            swapUsedBytes = swapTotal - swapFree,
        )
    }
}

/**
 * Memory + swap.
 * Chain: `/proc/meminfo` (readable by apps: `allow appdomain proc_meminfo`) -> `ActivityManager.MemoryInfo`
 * (total/avail only; no buff/cache, no swap). `memUsed = total - available` ("available" is the kernel's
 * MemAvailable, i.e. what `free` calls available). On Android swap is usually zram; SwapTotal reflects it.
 */
class MemoryCollector(private val files: SafeFiles, private val context: Context?) {

    class MemorySample(val memory: Reading<MemoryResult>, val swap: MetricDiagnostic)

    fun sample(): MemorySample {
        val tried = ArrayList<String>()
        val parsed = files.readText(files.proc("meminfo"), 256 * 1024)?.let { MeminfoParser.toResult(MeminfoParser.parse(it)) }
        if (parsed != null) {
            val swapAvail = parsed.swapTotalBytes > 0
            return MemorySample(
                Reading(parsed, MetricDiagnostic(Metric.MEMORY, Source.PROC_MEMINFO, true)),
                MetricDiagnostic(Metric.SWAP, Source.PROC_MEMINFO, swapAvail, note = if (swapAvail) null else "device reports no swap/zram"),
            )
        }
        tried += "/proc/meminfo unreadable or unparseable"
        val am = amReading()
        if (am != null) {
            return MemorySample(
                Reading(am, MetricDiagnostic(Metric.MEMORY, Source.ACTIVITY_MANAGER, true, note = "no buff/cache figure", tried = tried)),
                MetricDiagnostic(Metric.SWAP, Source.NONE, false, note = "swap not exposed by ActivityManager", tried = tried),
            )
        }
        tried += "ActivityManager unavailable"
        return MemorySample(
            Reading(null, MetricDiagnostic(Metric.MEMORY, Source.NONE, false, tried = tried)),
            MetricDiagnostic(Metric.SWAP, Source.NONE, false, tried = tried),
        )
    }

    /** Total physical RAM for DeviceInfo. */
    fun totalBytes(): Long = sample().memory.value?.totalBytes ?: 0L

    private fun amReading(): MemoryResult? = guarded {
        val am = context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@guarded null
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        if (mi.totalMem <= 0) return@guarded null
        val avail = mi.availMem.coerceIn(0, mi.totalMem)
        MemoryResult(mi.totalMem, mi.totalMem - avail, 0, 0, 0)
    }
}
