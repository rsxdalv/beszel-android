package dev.beszel.agent.collect

import java.io.File

/** Cumulative jiffies of one CPU line: `busy` = everything except idle+iowait. */
internal data class CpuTimes(val busy: Long, val total: Long)

internal data class ProcStat(val overall: CpuTimes, val perCore: Map<Int, CpuTimes>)

/** Overall busy % (0..100) and per-logical-CPU busy %, index = cpu number (offline CPUs = 0). */
data class CpuResult(val overallPercent: Double, val perCore: List<Int>)

internal object ProcStatParser {
    // 10^15 jiffies is ~3 million CPU-years at 100 Hz: anything above is garbage, and keeps sums far from overflow.
    private const val MAX_FIELD = 1_000_000_000_000_000L

    fun parse(text: String): ProcStat? {
        var overall: CpuTimes? = null
        val cores = sortedMapOf<Int, CpuTimes>()
        for (line in text.lineSequence()) {
            if (!line.startsWith("cpu")) continue
            val parts = line.trim().split(WS)
            val label = parts[0]
            val times = parseTimes(parts) ?: continue
            if (label == "cpu") {
                overall = times
            } else {
                val idx = label.substring(3).toIntOrNull() ?: continue
                if (idx < 0 || idx > 4096) continue
                cores[idx] = times
            }
        }
        // Some kernels omit the aggregate line; a sum of cores is equivalent.
        val agg = overall ?: if (cores.isNotEmpty()) {
            CpuTimes(cores.values.sumOf { it.busy }, cores.values.sumOf { it.total })
        } else {
            return null
        }
        return ProcStat(agg, cores)
    }

    /** fields: user nice system idle [iowait irq softirq steal guest guest_nice]; >= 4 required. */
    private fun parseTimes(parts: List<String>): CpuTimes? {
        if (parts.size < 5) return null
        val v = LongArray(8)
        for (i in 0 until 8) {
            val s = parts.getOrNull(i + 1)
            if (s == null) {
                v[i] = 0
                continue
            }
            val n = s.toLongOrNull() ?: return null
            if (n < 0 || n > MAX_FIELD) return null
            v[i] = n
        }
        // guest/guest_nice are already included in user/nice, so they are deliberately not summed again.
        val idle = v[3] + v[4]
        val total = v[0] + v[1] + v[2] + v[3] + v[4] + v[5] + v[6] + v[7]
        return CpuTimes((total - idle).coerceAtLeast(0), total)
    }

    private val WS = Regex("\\s+")
}

class CpuSample(val overall: Reading<Double>, val perCore: Reading<List<Int>>, val appCpuPercent: Double?)

/**
 * CPU utilisation, honest about what a normal app may read.
 *
 * Chain (first that yields a value wins):
 *  1. `/proc/stat` jiffy deltas: the real thing. SELinux (`neverallow all_untrusted_apps proc_stat`, since
 *     Android 8) makes it unreadable for ordinary apps, so this is mostly for rooted/emulator/dev devices.
 *  2. CPU-frequency ESTIMATE from `/sys/devices/system/cpu/cpuN/cpufreq`: `(cur-min)/(max-min)` per core
 *     (falls back to `cur/max` if min is unreadable). This reflects how hard the governor is clocking the core,
 *     NOT time spent non-idle; it is a coarse, noisy, DVFS-dependent proxy and is flagged `estimated`.
 *  3. Nothing: `cpuPercent` = 0.0 with `available = false`. We never substitute this app's own CPU use.
 *
 * Semantics of the first call with `/proc/stat` (no delta yet): if [warmupWindowMs] > 0 the collector takes a
 * baseline, sleeps that long once, and reads again; otherwise it reports unavailable ("warming up").
 * Single-threaded use only (the provider serialises `sample()`).
 */
class CpuCollector(
    private val files: SafeFiles,
    private val clock: CollectorClock,
    private val warmupWindowMs: Long = 200,
    private val appCpuTimeMs: () -> Long = { android.os.Process.getElapsedCpuTime() },
    private val fallbackCpuCount: () -> Int = { Runtime.getRuntime().availableProcessors() },
) {
    private var prev: ProcStat? = null
    private var last: CpuResult? = null

    private class FreqLimits(val max: Long, val min: Long?)

    private val limits = HashMap<Int, FreqLimits>()

    private var lastAppCpuMs = -1L
    private var lastAppWallMs = -1L

    fun sample(): CpuSample {
        val app = sampleApp()
        val tried = ArrayList<String>()

        val stat = fromProcStat(tried)
        if (stat.handled) {
            val r = stat.result
            return if (r != null) {
                CpuSample(
                    Reading(r.overallPercent, MetricDiagnostic(Metric.CPU, Source.PROC_STAT, true, tried = tried.toList())),
                    Reading(r.perCore, MetricDiagnostic(Metric.CPU_PER_CORE, Source.PROC_STAT, true, tried = tried.toList())),
                    app,
                )
            } else {
                unavailable(stat.note ?: "no delta yet", tried, app)
            }
        }

        val est = fromCpuFreq(tried)
        if (est != null) {
            return CpuSample(
                Reading(est.overallPercent, MetricDiagnostic(Metric.CPU, Source.CPUFREQ_ESTIMATE, true, estimated = true,
                    note = "clock-frequency proxy, not real utilisation", tried = tried.toList())),
                Reading(est.perCore, MetricDiagnostic(Metric.CPU_PER_CORE, Source.CPUFREQ_ESTIMATE, true, estimated = true,
                    note = "clock-frequency proxy, not real utilisation", tried = tried.toList())),
                app,
            )
        }
        return unavailable("no readable CPU source on this device", tried, app)
    }

    private fun unavailable(note: String, tried: List<String>, app: Double?): CpuSample = CpuSample(
        Reading(null, MetricDiagnostic(Metric.CPU, Source.NONE, false, note = note, tried = tried.toList())),
        Reading(null, MetricDiagnostic(Metric.CPU_PER_CORE, Source.NONE, false, note = note, tried = tried.toList())),
        app,
    )

    private class StatOutcome(val handled: Boolean, val result: CpuResult? = null, val note: String? = null)

    // ---- source 1: /proc/stat -------------------------------------------------------------------------

    private fun readStat(): ProcStat? = files.readText(files.proc("stat"), 256 * 1024)?.let { ProcStatParser.parse(it) }

    private fun fromProcStat(tried: MutableList<String>): StatOutcome {
        val cur = readStat()
        if (cur == null) {
            tried += "/proc/stat unreadable or unparseable"
            return StatOutcome(handled = false)
        }
        var base = prev
        var now = cur
        if (base == null) {
            if (warmupWindowMs <= 0) {
                prev = cur
                return StatOutcome(true, null, "warming up: needs two /proc/stat readings")
            }
            base = cur
            clock.sleep(warmupWindowMs)
            now = readStat() ?: run {
                prev = cur
                return StatOutcome(true, null, "warming up: second /proc/stat read failed")
            }
        }
        val dTotal = now.overall.total - base.overall.total
        val dBusy = now.overall.busy - base.overall.busy
        if (dTotal < 0 || dBusy < 0) {
            // Counter reset (reboot cannot happen mid-process; hot-plug or a quirky kernel can): re-baseline.
            prev = now
            return StatOutcome(true, last, "counters went backwards; re-baselined")
        }
        if (dTotal == 0L) {
            // No jiffies elapsed since the baseline (sampled twice within one tick): keep baseline, reuse last value.
            return StatOutcome(true, last, "no jiffies elapsed since last sample")
        }
        val overall = (dBusy.toDouble() / dTotal * 100.0).coerceIn(0.0, 100.0)
        val maxIdx = now.perCore.keys.maxOrNull() ?: -1
        val perCore = IntArray(maxIdx + 1)
        for ((idx, t) in now.perCore) {
            val b = base.perCore[idx] ?: continue
            val dt = t.total - b.total
            val db = t.busy - b.busy
            if (dt > 0 && db >= 0) perCore[idx] = Math.round((db.toDouble() / dt * 100.0).coerceIn(0.0, 100.0)).toInt()
        }
        prev = now
        val result = CpuResult(overall, perCore.toList())
        last = result
        return StatOutcome(true, result)
    }

    // ---- source 2: cpufreq estimate -------------------------------------------------------------------

    private fun cpuIndices(): List<Int> {
        val names = files.list(files.sys("devices/system/cpu"))
        val idx = names?.mapNotNull { n -> CPU_DIR.matchEntire(n)?.groupValues?.get(1)?.toIntOrNull() }?.sorted()
        if (!idx.isNullOrEmpty()) return idx
        return (0 until fallbackCpuCount().coerceIn(1, 256)).toList()
    }

    private fun fromCpuFreq(tried: MutableList<String>): CpuResult? {
        val indices = cpuIndices()
        val maxIdx = indices.maxOrNull() ?: return null
        val perCore = IntArray(maxIdx + 1)
        var sum = 0.0
        var n = 0
        for (i in indices) {
            val dir = files.sys("devices/system/cpu/cpu$i/cpufreq")
            val cur = readKhz(dir, "scaling_cur_freq", "cpuinfo_cur_freq") ?: continue // offline core or blocked
            val lim = limits[i] ?: run {
                val max = readKhz(dir, "cpuinfo_max_freq", "scaling_max_freq") ?: return@run null
                val min = readKhz(dir, "cpuinfo_min_freq", "scaling_min_freq")
                FreqLimits(max, min).also { limits[i] = it }
            } ?: continue
            val pct = freqPercent(cur, lim.min, lim.max)
            perCore[i] = Math.round(pct).toInt()
            sum += pct
            n++
        }
        if (n == 0) {
            tried += "cpufreq unreadable (no scaling_cur_freq/cpuinfo_max_freq)"
            return null
        }
        return CpuResult((sum / n).coerceIn(0.0, 100.0), perCore.toList())
    }

    private fun readKhz(dir: File, vararg names: String): Long? {
        for (name in names) {
            val v = files.readLong(File(dir, name))
            if (v != null && v > 0 && v < 100_000_000) return v // kHz; 100 GHz sanity bound
        }
        return null
    }

    private fun freqPercent(cur: Long, min: Long?, max: Long): Double {
        val ratio = if (min != null && min in 1 until max) (cur - min).toDouble() / (max - min) else cur.toDouble() / max
        return (ratio * 100.0).coerceIn(0.0, 100.0)
    }

    // ---- this app's own CPU use (diagnostics only) ------------------------------------------------------

    private fun sampleApp(): Double? = guarded {
        val cpu = appCpuTimeMs()
        val wall = clock.elapsedRealtimeMs()
        var out: Double? = null
        if (lastAppCpuMs >= 0 && wall > lastAppWallMs && cpu >= lastAppCpuMs) {
            val cpus = fallbackCpuCount().coerceAtLeast(1)
            out = ((cpu - lastAppCpuMs).toDouble() / ((wall - lastAppWallMs) * cpus) * 100.0).coerceIn(0.0, 100.0)
        }
        lastAppCpuMs = cpu
        lastAppWallMs = wall
        out
    }

    private companion object {
        val CPU_DIR = Regex("cpu(\\d+)")
    }
}
