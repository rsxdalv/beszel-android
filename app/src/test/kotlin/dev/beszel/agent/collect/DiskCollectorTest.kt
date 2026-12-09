package dev.beszel.agent.collect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiskCollectorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val bs = ShadowStatFs.BLOCK_SIZE.toLong()

    private fun collector(tree: File, reader: TextReader = TextReader.Default, extra: Boolean = false, dir: File = File("/fake-data")) =
        DiskCollector(Fixtures.files(tree, reader), context, { dir }, extra)

    @Test fun dataPartitionTotalAndUsedFromStatFs() {
        ShadowStatFs.registerStats("/fake-data", 1_000_000, 250_000, 240_000)
        val s = collector(Fixtures.emptyTree()).sample()
        val d = s.disks.value!!.single()
        assertEquals("data", d.name)
        assertEquals("/data", d.mountPoint)
        assertEquals(1_000_000 * bs, d.totalBytes)
        assertEquals(750_000 * bs, d.usedBytes) // total - free (df semantics)
        assertEquals(Source.STATFS, s.disks.diagnostic.source)
        assertNull(d.readBytesTotal)
        assertFalse(s.io.available)
    }

    @Test fun statFsFailureIsContained() {
        ShadowStatFs.reset()
        val s = collector(Fixtures.emptyTree(), dir = File("/definitely/not/a/real/path")).sample()
        assertNull(s.disks.value)
        assertFalse(s.disks.diagnostic.available)
    }

    @Test fun secondaryVolumeListedOnlyWhenItIsADifferentFilesystem() {
        ShadowStatFs.registerStats("/fake-data", 1_000_000, 250_000, 240_000)
        val ext = context.getExternalFilesDirs(null).filterNotNull().first()
        // emulated storage: same filesystem as /data -> identical stats -> no duplicate entry
        ShadowStatFs.registerStats(ext, 1_000_000, 250_000, 240_000)
        assertEquals(1, collector(Fixtures.emptyTree(), extra = true).sample().disks.value!!.size)
        // a real SD card has its own size
        ShadowStatFs.registerStats(ext, 500_000, 100_000, 100_000)
        val disks = collector(Fixtures.emptyTree(), extra = true).sample().disks.value!!
        assertEquals(2, disks.size)
        assertEquals("sdcard1", disks[1].name)
        assertEquals(500_000 * bs, disks[1].totalBytes)
        assertEquals(400_000 * bs, disks[1].usedBytes)
    }

    // ---- IO counters ---------------------------------------------------------------------------------------

    @Test fun diskstatsSumsOnlyWholePhysicalDisks() {
        val text = File(Fixtures.scenario("open"), "proc/diskstats").readText()
        val io = DiskStatsParser.parseProcDiskstats(text)!!
        // sda only: sda1 (partition), dm-0, loop0 and zram0 are excluded to avoid double counting
        assertEquals(9_876_544L * 512, io.readBytes)
        assertEquals(5_432_198L * 512, io.writeBytes)
    }

    @Test fun diskstatsGarbageIsRejected() {
        for (bad in listOf("", "x y z", " 8 0 sda a b c d e f g h", " 8 0 sda 1 2", " 8 0 sda 1 2 -3 4 5 6 -7 8 9 10",
            " 8 0 sda 1 2 99999999999999999999 4 5 6 7 8 9 10", " 8 0 loop0 1 2 3 4 5 6 7 8 9 10")) {
            assertNull("input: $bad", DiskStatsParser.parseProcDiskstats(bad))
        }
    }

    @Test fun ioFromProcDiskstatsIsAttachedToDataDiskAndMonotonic() {
        ShadowStatFs.registerStats("/fake-data", 1000, 500, 500)
        val tree = Fixtures.scenario("open")
        val c = collector(tree)
        val first = c.sample()
        assertEquals(Source.PROC_DISKSTATS, first.io.source)
        assertEquals(9_876_544L * 512, first.disks.value!![0].readBytesTotal)
        // counters reset (e.g. device re-enumerated): reported total must not go backwards
        Fixtures.write(tree, "proc/diskstats", " 259 0 sda 1 0 100 0 1 0 50 0 0 0 0\n")
        val after = c.sample().disks.value!![0]
        assertTrue(after.readBytesTotal!! >= 9_876_544L * 512)
        assertTrue(after.writeBytesTotal!! >= 5_432_198L * 512)
    }

    @Test fun ioFallsBackToSysBlockStatWhenProcDiskstatsDenied() {
        ShadowStatFs.registerStats("/fake-data", 1000, 500, 500)
        val tree = Fixtures.scenario("open")
        val s = collector(tree, DenyingReader(listOf(File(tree, "proc")))).sample()
        assertEquals(Source.SYS_BLOCK_STAT, s.io.source)
        assertEquals(9_876_544L * 512, s.disks.value!![0].readBytesTotal)
    }

    @Test fun lockedDownHasNoIoButStillHasUsage() {
        ShadowStatFs.registerStats("/fake-data", 1000, 500, 500)
        val tree = Fixtures.scenario("locked")
        val s = collector(tree, DenyingReader(listOf(File(tree, "proc/diskstats"), File(tree, "sys/block")))).sample()
        assertFalse(s.io.available)
        assertEquals(Source.NONE, s.io.source)
        assertNull(s.disks.value!![0].readBytesTotal)
        assertEquals(1, s.disks.value!!.size)
    }
}
