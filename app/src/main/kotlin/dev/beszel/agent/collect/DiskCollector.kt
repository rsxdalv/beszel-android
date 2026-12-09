package dev.beszel.agent.collect

import android.content.Context
import android.os.Environment
import android.os.StatFs
import dev.beszel.core.DiskUsage
import java.io.File

internal data class DiskIo(val readBytes: Long, val writeBytes: Long)

internal object DiskStatsParser {
    private val WHOLE_DISK = Regex("^(sd[a-z]+|mmcblk\\d+|nvme\\d+n\\d+|vd[a-z]+|xvd[a-z]+)$")
    private const val SECTOR = 512L
    private const val MAX_SECTORS = Long.MAX_VALUE / 1024 / SECTOR

    fun isWholeDisk(name: String) = WHOLE_DISK.matches(name)

    /** /proc/diskstats: "major minor name <11+ stat fields>". Sums whole physical disks only (partitions, dm-*, loop, zram excluded). */
    fun parseProcDiskstats(text: String): DiskIo? {
        var r = 0L
        var w = 0L
        var seen = false
        for (line in text.lineSequence()) {
            val p = line.trim().split(Regex("\\s+"))
            if (p.size < 10) continue
            val name = p[2]
            if (!isWholeDisk(name)) continue
            val io = fromStatFields(p.subList(3, p.size)) ?: continue
            r += io.readBytes
            w += io.writeBytes
            seen = true
        }
        return if (seen) DiskIo(r, w) else null
    }

    /** Fields of /sys/block/<dev>/stat (same layout as /proc/diskstats after the name). */
    fun fromStatFields(f: List<String>): DiskIo? {
        if (f.size < 7) return null
        val rs = f[2].toLongOrNull() ?: return null
        val ws = f[6].toLongOrNull() ?: return null
        if (rs < 0 || ws < 0 || rs > MAX_SECTORS || ws > MAX_SECTORS) return null
        return DiskIo(rs * SECTOR, ws * SECTOR)
    }
}

/**
 * Disk usage via [StatFs] (always works for the app-visible data partition; no permission).
 * disks[0] is the internal data partition ("data", mount "/data"). Additional entries are removable/secondary
 * storage volumes whose stats differ from the data partition's (the emulated "shared storage" is the SAME
 * filesystem as /data on modern Android and is deliberately NOT listed twice).
 *
 * `used = total - free(bfree)` like `df`; reserved blocks are therefore counted as used.
 * IO counters (`/proc/diskstats`, then `/sys/block/<dev>/stat`) are attached to disks[0] only when readable,
 * which for untrusted apps they essentially never are (no sepolicy grant). Those counters are device-wide (all
 * physical disks summed), not per-partition.
 */
class DiskCollector(
    private val files: SafeFiles,
    private val context: Context?,
    private val dataDir: () -> File = { Environment.getDataDirectory() },
    private val includeExtraVolumes: Boolean = true,
) {
    private val readCounter = MonotonicCounter()
    private val writeCounter = MonotonicCounter()

    class DiskSample(val disks: Reading<List<DiskUsage>>, val io: MetricDiagnostic)

    fun sample(): DiskSample {
        val data = guarded { stat("data", "/data", dataDir()) }
        if (data == null) {
            val d = MetricDiagnostic(Metric.DISK, Source.NONE, false, note = "StatFs failed on data directory")
            return DiskSample(Reading(null, d), MetricDiagnostic(Metric.DISK_IO, Source.NONE, false, note = "no disk"))
        }
        val (io, ioDiag) = readIo()
        val first = if (io != null) {
            data.copy(readBytesTotal = readCounter.adjust(io.readBytes), writeBytesTotal = writeCounter.adjust(io.writeBytes))
        } else data
        val all = ArrayList<DiskUsage>()
        all += first
        if (includeExtraVolumes) all += extraVolumes(first)
        return DiskSample(Reading(all, MetricDiagnostic(Metric.DISK, Source.STATFS, true)), ioDiag)
    }

    private fun stat(name: String, mount: String, dir: File): DiskUsage? {
        val fs = StatFs(dir.path)
        val total = fs.blockCountLong * fs.blockSizeLong
        val free = fs.freeBlocksLong * fs.blockSizeLong
        if (total <= 0) return null
        return DiskUsage(name, mount, total, (total - free.coerceIn(0, total)))
    }

    private fun extraVolumes(primary: DiskUsage): List<DiskUsage> {
        val ctx = context ?: return emptyList()
        val dirs = guarded { ctx.getExternalFilesDirs(null).filterNotNull() } ?: return emptyList()
        val out = ArrayList<DiskUsage>()
        for (d in dirs) {
            val root = volumeRoot(d)
            val u = guarded { stat("sdcard${out.size + 1}", root, if (d.exists()) d else File(root)) } ?: continue
            // Emulated primary storage lives on /data: identical totals mean "same filesystem", skip.
            if (u.totalBytes == primary.totalBytes) continue
            out += u
        }
        return out
    }

    /** "/storage/XXXX-XXXX/Android/data/pkg/files" -> "/storage/XXXX-XXXX". */
    private fun volumeRoot(d: File): String {
        val p = d.path
        val i = p.indexOf("/Android/")
        return if (i > 0) p.substring(0, i) else p
    }

    private fun readIo(): Pair<DiskIo?, MetricDiagnostic> {
        val tried = ArrayList<String>()
        files.readText(files.proc("diskstats"), 256 * 1024)?.let { DiskStatsParser.parseProcDiskstats(it) }?.let {
            return it to MetricDiagnostic(Metric.DISK_IO, Source.PROC_DISKSTATS, true)
        }
        tried += "/proc/diskstats unreadable"
        val blocks = files.list(files.sys("block"))?.filter { DiskStatsParser.isWholeDisk(it) }.orEmpty()
        var r = 0L
        var w = 0L
        var seen = false
        for (b in blocks) {
            val line = files.readLine(files.sys("block/$b/stat")) ?: continue
            val io = DiskStatsParser.fromStatFields(line.split(Regex("\\s+"))) ?: continue
            r += io.readBytes
            w += io.writeBytes
            seen = true
        }
        if (seen) return DiskIo(r, w) to MetricDiagnostic(Metric.DISK_IO, Source.SYS_BLOCK_STAT, true, tried = tried)
        tried += "/sys/block/*/stat unreadable"
        return null to MetricDiagnostic(Metric.DISK_IO, Source.NONE, false, note = "blocked by SELinux on most devices", tried = tried)
    }
}
