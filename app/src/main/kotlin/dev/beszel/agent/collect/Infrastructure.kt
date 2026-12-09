package dev.beszel.agent.collect

import android.os.SystemClock
import java.io.File
import java.io.FileInputStream

/** Time + sleeping, injectable so tests are deterministic and never really sleep. */
interface CollectorClock {
    /** Wall clock, ms since epoch (snapshot timestamp). */
    fun wallMs(): Long

    /** Monotonic ms since boot INCLUDING deep sleep (SystemClock.elapsedRealtime). */
    fun elapsedRealtimeMs(): Long

    /** Block the calling thread; used only for the optional one-time CPU warm-up window. */
    fun sleep(ms: Long)

    object System : CollectorClock {
        override fun wallMs() = java.lang.System.currentTimeMillis()
        override fun elapsedRealtimeMs() = SystemClock.elapsedRealtime()
        override fun sleep(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

/** Raw text read. May throw anything (SecurityException, IOException, ...); [SafeFiles] contains it. */
fun interface TextReader {
    fun read(file: File, maxBytes: Int): String

    companion object {
        val Default = TextReader { file, maxBytes ->
            FileInputStream(file).use { input ->
                // procfs/sysfs report length 0, so stream-read up to a cap instead of trusting File.length().
                val buf = ByteArray(minOf(maxBytes, 64 * 1024))
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toString(Charsets.UTF_8.name())
            }
        }
    }
}

/**
 * Defensive access to /proc and /sys. Every failure mode of a locked-down Android
 * (ENOENT, EACCES surfacing as FileNotFoundException/IOException, SecurityException, ...)
 * becomes `null`; nothing here ever throws. Roots are injectable for fixture-tree tests.
 */
class SafeFiles(
    val procRoot: String = "/proc",
    val sysRoot: String = "/sys",
    private val reader: TextReader = TextReader.Default,
) {
    fun proc(relative: String): File = File(procRoot, relative)
    fun sys(relative: String): File = File(sysRoot, relative)

    /** Whole file as text, or null if missing/unreadable. */
    fun readText(file: File, maxBytes: Int = DEFAULT_MAX_BYTES): String? = try {
        reader.read(file, maxBytes)
    } catch (_: Exception) {
        null
    }

    /** First line, trimmed; null if unreadable or blank. */
    fun readLine(file: File): String? =
        readText(file, 4096)?.lineSequence()?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    fun readLong(file: File): Long? = readLine(file)?.toLongOrNull()

    /** Child names of a directory, sorted; null when it cannot be listed. */
    fun list(dir: File): List<String>? = try {
        dir.list()?.sorted()
    } catch (_: Exception) {
        null
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 1 shl 20
    }
}

/** Run [block], returning null on any non-fatal failure. Collectors must never crash the service. */
internal inline fun <T> guarded(block: () -> T?): T? = try {
    block()
} catch (_: Exception) {
    null
}

/**
 * Turns a raw cumulative counter into a monotonic one.
 * A decrease (interface re-created, kernel counter reset, 32-bit wrap) is treated as "counter restarted
 * from 0": the previous raw value is added to an offset so downstream rate maths never sees a negative delta.
 */
internal class MonotonicCounter {
    private var offset = 0L
    private var lastRaw = -1L

    fun adjust(raw: Long): Long {
        if (lastRaw >= 0 && raw < lastRaw) {
            offset = saturatingAdd(offset, lastRaw)
        }
        lastRaw = raw
        return saturatingAdd(offset, raw)
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        val r = a + b
        return if (r < 0) Long.MAX_VALUE else r
    }
}
