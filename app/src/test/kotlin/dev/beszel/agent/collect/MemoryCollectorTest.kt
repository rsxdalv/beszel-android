package dev.beszel.agent.collect

import android.app.ActivityManager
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemoryCollectorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun kb(n: Long) = n * 1024

    @Test fun parsesRealisticMeminfo() {
        val tree = Fixtures.scenario("locked")
        val s = MemoryCollector(Fixtures.files(tree), context).sample()
        val m = s.memory.value!!
        assertEquals(kb(7653344), m.totalBytes)
        assertEquals(kb(7653344 - 3865408), m.usedBytes) // used = total - MemAvailable
        assertEquals(kb(5748 + 3532768), m.buffCacheBytes) // Buffers + Cached
        assertEquals(kb(4194300), m.swapTotalBytes)
        assertEquals(kb(4194300 - 3010256), m.swapUsedBytes)
        assertEquals(Source.PROC_MEMINFO, s.memory.diagnostic.source)
        assertTrue(s.memory.diagnostic.available)
        assertTrue(s.swap.available)
    }

    @Test fun oldKernelWithoutMemAvailableUsesFreePlusBuffersPlusCache() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "proc/meminfo", "MemTotal: 1000 kB\nMemFree: 100 kB\nBuffers: 50 kB\nCached: 250 kB\n")
        val m = MemoryCollector(Fixtures.files(tree), context).sample().memory.value!!
        assertEquals(kb(600), m.usedBytes)
        assertEquals(kb(300), m.buffCacheBytes)
        assertEquals(0, m.swapTotalBytes)
    }

    @Test fun noSwapMeansSwapDiagnosticUnavailableButMemoryFine() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "proc/meminfo", "MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 400 kB\nSwapTotal: 0 kB\nSwapFree: 0 kB\n")
        val s = MemoryCollector(Fixtures.files(tree), context).sample()
        assertTrue(s.memory.diagnostic.available)
        assertFalse(s.swap.available)
        assertEquals(0, s.memory.value!!.swapUsedBytes)
    }

    @Test fun availableLargerThanTotalAndSwapFreeLargerThanTotalAreClamped() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "proc/meminfo", "MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 5000 kB\nSwapTotal: 100 kB\nSwapFree: 900 kB\n")
        val m = MemoryCollector(Fixtures.files(tree), context).sample().memory.value!!
        assertEquals(0, m.usedBytes)
        assertEquals(0, m.swapUsedBytes)
    }

    @Test fun garbageMeminfoFallsBackToActivityManager() {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 6_000_000_000L; availMem = 1_500_000_000L })
        for (junk in listOf("", "garbage\n\u0000\u0001", "MemTotal: abc kB\n", "MemTotal: 0 kB\nMemFree: 1 kB\n",
            "MemTotal: 99999999999999999999 kB\nMemAvailable: 1 kB\n", "MemTotal: 9223372036854775807 kB\nMemAvailable: 1 kB\n",
            "MemTotal: -5 kB\nMemAvailable: 1 kB\n")) {
            val tree = Fixtures.emptyTree()
            Fixtures.write(tree, "proc/meminfo", junk)
            val s = MemoryCollector(Fixtures.files(tree), context).sample()
            assertEquals("junk: $junk", Source.ACTIVITY_MANAGER, s.memory.diagnostic.source)
            val m = s.memory.value!!
            assertEquals(6_000_000_000L, m.totalBytes)
            assertEquals(4_500_000_000L, m.usedBytes)
            assertEquals(0, m.buffCacheBytes)
            assertFalse("swap unknown via AM", s.swap.available)
            assertTrue(s.memory.diagnostic.tried.isNotEmpty())
        }
    }

    @Test fun missingMeminfoFileAndNoContextIsUnavailableNotZeroFabricated() {
        val s = MemoryCollector(Fixtures.files(Fixtures.emptyTree()), null).sample()
        assertNull(s.memory.value)
        assertFalse(s.memory.diagnostic.available)
        assertEquals(Source.NONE, s.memory.diagnostic.source)
    }

    @Test fun deniedMeminfoIsContained() {
        val tree = Fixtures.scenario("locked")
        val reader = DenyingReader(listOf(File(tree, "proc")), DenyingReader.Mode.SECURITY)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 2_000_000L; availMem = 500_000L })
        val s = MemoryCollector(Fixtures.files(tree, reader), context).sample()
        assertEquals(Source.ACTIVITY_MANAGER, s.memory.diagnostic.source)
        assertEquals(2_000_000L, MemoryCollector(Fixtures.files(tree, reader), context).totalBytes())
    }

    @Test fun hugeButValidValuesDoNotOverflow() {
        val tree = Fixtures.emptyTree()
        // ~8 EiB / 1024 kB: right at the limit of what fits in Long bytes
        Fixtures.write(tree, "proc/meminfo", "MemTotal: 8000000000000000 kB\nMemAvailable: 4000000000000000 kB\nSwapTotal: 8000000000000000 kB\nSwapFree: 1 kB\n")
        val m = MemoryCollector(Fixtures.files(tree), context).sample().memory.value!!
        assertTrue(m.totalBytes > 0 && m.usedBytes >= 0 && m.swapUsedBytes >= 0)
    }
}

