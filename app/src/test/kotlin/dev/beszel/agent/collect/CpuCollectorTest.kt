package dev.beszel.agent.collect

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CpuCollectorTest {

    private fun collector(tree: File, clock: FakeClock = FakeClock(), warmup: Long = 0, reader: TextReader = TextReader.Default,
                          app: () -> Long = { 0 }) =
        CpuCollector(Fixtures.files(tree, reader), clock, warmup, app) { 8 }

    private fun writeStat(tree: File, vararg rows: LongArray) = Fixtures.write(tree, "proc/stat", Fixtures.stat(*rows))

    // ---- parser -----------------------------------------------------------------------------------

    @Test fun parsesRealisticProcStatFixture() {
        val text = File(Fixtures.scenario("open"), "proc/stat").readText()
        val p = ProcStatParser.parse(text)!!
        assertEquals(8, p.perCore.size)
        // total = user+nice+system+idle+iowait+irq+softirq+steal, busy = total - idle - iowait
        val c0 = p.perCore[0]!!
        assertEquals(512345L + 11234 + 298765 + 8923456 + 5678 + 0 + 15432 + 0, c0.total)
        assertEquals(c0.total - 8923456 - 5678, c0.busy)
        assertEquals(p.perCore.values.sumOf { it.total }, p.overall.total)
    }

    @Test fun parserHandlesOldFourFieldKernelsAndMissingAggregate() {
        val p = ProcStatParser.parse("cpu  100 0 50 850\n")!!
        assertEquals(CpuTimes(150, 1000), p.overall)
        val noAgg = ProcStatParser.parse("cpu0 10 0 10 80\ncpu1 20 0 0 80\n")!!
        assertEquals(CpuTimes(40, 200), noAgg.overall)
    }

    @Test fun parserRejectsGarbage() {
        for (bad in listOf("", "\n\n", "hello world", "cpu  abc def ghi jkl", "cpu  1 2", "cpu  -5 0 0 10",
            "cpu  99999999999999999999 0 0 0", "cpu  9223372036854775807 0 0 9223372036854775807", "\u0000\u0000\u0000",
            "cpu0 1 2 3 x\ncpuX 1 2 3 4\n", "intr 1 2 3\n")) {
            assertNull("input: $bad", ProcStatParser.parse(bad))
        }
    }

    @Test fun parserSkipsBadCoreLinesButKeepsGoodOnes() {
        val p = ProcStatParser.parse("cpu  30 0 0 70\ncpu0 10 0 0 40\ncpu1 zzz 0 0 0\ncpu9999999 1 1 1 1\ncpu2 20 0 0 30\n")!!
        assertEquals(setOf(0, 2), p.perCore.keys)
    }

    // ---- /proc/stat delta math ------------------------------------------------------------------------

    @Test fun deltaMathOverallAndPerCore() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        writeStat(tree, Fixtures.row(100, 900), Fixtures.row(100, 900))
        val first = c.sample()
        assertFalse("no delta yet", first.overall.diagnostic.available)
        assertNull(first.overall.value)
        assertTrue(first.overall.diagnostic.note!!.contains("warming up"))

        // core0: +50 busy +50 idle = 50%; core1: +0 busy +100 idle = 0%. Overall: 50 busy / 200 total = 25%.
        writeStat(tree, Fixtures.row(150, 950), Fixtures.row(100, 1000))
        val s = c.sample()
        assertEquals(25.0, s.overall.value!!, 1e-9)
        assertEquals(listOf(50, 0), s.perCore.value)
        assertEquals(Source.PROC_STAT, s.overall.diagnostic.source)
        assertTrue(s.overall.diagnostic.available)
        assertFalse(s.overall.diagnostic.estimated)
    }

    @Test fun iowaitCountsAsIdleAndStealAsBusy() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        writeStat(tree, longArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
        c.sample()
        // user 0, idle 0, iowait +50, steal +50 -> busy 50 of 100
        writeStat(tree, longArrayOf(0, 0, 0, 0, 50, 0, 0, 50))
        assertEquals(50.0, c.sample().overall.value!!, 1e-9)
    }

    @Test fun counterResetReturnsLastGoodValueThenRecovers() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        writeStat(tree, Fixtures.row(1000, 9000))
        c.sample()
        writeStat(tree, Fixtures.row(1100, 9100))
        assertEquals(50.0, c.sample().overall.value!!, 1e-9)
        // counters go backwards (hot-plug / quirky kernel): never negative, never garbage; keep last good value
        writeStat(tree, Fixtures.row(10, 90))
        val reset = c.sample()
        assertEquals(50.0, reset.overall.value!!, 1e-9)
        assertTrue(reset.overall.diagnostic.available)
        // and the new baseline is used from then on
        writeStat(tree, Fixtures.row(40, 160))
        assertEquals(30.0 / 100 * 100, c.sample().overall.value!!, 1e-9)
    }

    @Test fun counterResetBeforeAnyGoodValueIsUnavailableNotZero() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        writeStat(tree, Fixtures.row(1000, 9000))
        c.sample()
        writeStat(tree, Fixtures.row(10, 90))
        val s = c.sample()
        assertNull(s.overall.value)
        assertFalse(s.overall.diagnostic.available)
    }

    @Test fun zeroElapsedJiffiesKeepsBaselineAndLastValue() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        writeStat(tree, Fixtures.row(100, 900))
        c.sample()
        writeStat(tree, Fixtures.row(200, 1000))
        assertEquals(50.0, c.sample().overall.value!!, 1e-9)
        assertEquals(50.0, c.sample().overall.value!!, 1e-9) // identical file again
        writeStat(tree, Fixtures.row(200, 1100))
        assertEquals(0.0, c.sample().overall.value!!, 1e-9)
    }

    @Test fun percentIsClampedWhenIowaitGoesBackwards() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        writeStat(tree, longArrayOf(100, 0, 0, 100, 500, 0, 0, 0))
        c.sample()
        // iowait decreases (known kernel quirk) while user rises: busy delta can exceed total delta
        writeStat(tree, longArrayOf(200, 0, 0, 150, 450, 0, 0, 0))
        val v = c.sample().overall.value!!
        assertTrue("in range: $v", v in 0.0..100.0)
    }

    @Test fun warmupWindowBlocksOnceAndYieldsAValueOnFirstCall() {
        val tree = Fixtures.emptyTree()
        val clock = FakeClock()
        writeStat(tree, Fixtures.row(100, 900), Fixtures.row(0, 1000))
        clock.onSleep = { writeStat(tree, Fixtures.row(130, 970), Fixtures.row(0, 1100)) }
        val c = collector(tree, clock, warmup = 200)
        val first = c.sample()
        assertEquals(200L, clock.sleptMs)
        // overall: busy +30 of total +200 = 15%
        assertEquals(15.0, first.overall.value!!, 1e-9)
        assertEquals(listOf(30, 0), first.perCore.value)
        // second sample must not sleep again
        writeStat(tree, Fixtures.row(160, 1040), Fixtures.row(0, 1200))
        c.sample()
        assertEquals(200L, clock.sleptMs)
    }

    @Test fun sparseCoreIndicesProduceZeroForMissingCores() {
        val tree = Fixtures.emptyTree()
        val c = collector(tree)
        Fixtures.write(tree, "proc/stat", "cpu  100 0 0 100\ncpu0 50 0 0 50\ncpu3 50 0 0 50\n")
        c.sample()
        Fixtures.write(tree, "proc/stat", "cpu  150 0 0 150\ncpu0 75 0 0 75\ncpu3 75 0 0 75\n")
        assertEquals(listOf(50, 0, 0, 50), c.sample().perCore.value)
    }

    // ---- cpufreq estimate ---------------------------------------------------------------------------------

    private fun lockedTree(): File = Fixtures.scenario("locked")

    private fun denyProc(tree: File) = DenyingReader(listOf(File(tree, "proc/stat")))

    @Test fun lockedDownDeviceFallsBackToLabelledFrequencyEstimate() {
        val tree = lockedTree()
        val s = collector(tree, reader = denyProc(tree)).sample()
        val d = s.overall.diagnostic
        assertEquals(Source.CPUFREQ_ESTIMATE, d.source)
        assertTrue(d.available)
        assertTrue("must be flagged as estimate", d.estimated)
        assertTrue(d.describe().contains("estimated"))
        assertTrue(d.tried.any { it.contains("/proc/stat") })
        // little: (1401-324)/(1803-324)=72.8%, mid: (2000-402)/(2348-402)=82.1%, big: 100%
        assertEquals(listOf(73, 73, 73, 73, 82, 82, 100, 100), s.perCore.value)
        assertEquals(81.94, s.overall.value!!, 0.05)
        assertTrue(s.perCore.diagnostic.estimated)
    }

    @Test fun estimateNeedsNoPreviousSampleSoFirstCallWorks() {
        val tree = lockedTree()
        val c = collector(tree, reader = denyProc(tree))
        assertNotNull(c.sample().overall.value)
    }

    @Test fun offlineCoreReadsZeroAndIsExcludedFromAverage() {
        val tree = lockedTree()
        File(tree, "sys/devices/system/cpu/cpu7/cpufreq").deleteRecursively() // core 7 (big, 100%) goes offline
        val s = collector(tree, reader = denyProc(tree)).sample()
        assertEquals(0, s.perCore.value!![7])
        // mean of the other 7: (4*72.82 + 2*82.12 + 100) / 7
        assertEquals((4 * 72.82 + 2 * 82.12 + 100.0) / 7, s.overall.value!!, 0.1)
    }

    @Test fun missingMinFrequencyFallsBackToCurOverMax() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq", "900000\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq", "1800000\n")
        val s = collector(tree).sample()
        assertEquals(50.0, s.overall.value!!, 1e-9)
    }

    @Test fun scalingMaxUsedWhenCpuinfoMaxMissingAndGarbageValuesIgnored() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq", "900000\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq", "1800000\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu1/cpufreq/scaling_cur_freq", "not-a-number\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu1/cpufreq/cpuinfo_max_freq", "1800000\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu2/cpufreq/scaling_cur_freq", "999999999999999999\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu2/cpufreq/cpuinfo_max_freq", "1800000\n")
        val s = collector(tree).sample()
        assertEquals(50.0, s.overall.value!!, 1e-9)
        assertEquals(listOf(50, 0, 0), s.perCore.value)
    }

    @Test fun curAboveMaxIsClampedTo100() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq", "3000000\n")
        Fixtures.write(tree, "sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq", "1800000\n")
        assertEquals(100.0, collector(tree).sample().overall.value!!, 1e-9)
    }

    @Test fun garbageProcStatFallsThroughToEstimate() {
        val tree = lockedTree()
        Fixtures.write(tree, "proc/stat", "this is not a stat file\n\u0000\u0001")
        val s = collector(tree).sample()
        assertEquals(Source.CPUFREQ_ESTIMATE, s.overall.diagnostic.source)
    }

    // ---- nothing readable --------------------------------------------------------------------------------------

    @Test fun nothingReadableIsUnavailableNotFabricated() {
        val s = collector(Fixtures.emptyTree()).sample()
        assertNull(s.overall.value)
        assertNull(s.perCore.value)
        assertFalse(s.overall.diagnostic.available)
        assertEquals(Source.NONE, s.overall.diagnostic.source)
        assertTrue(s.overall.diagnostic.describe().startsWith("not available"))
    }

    @Test fun everyReadThrowingIsContained() {
        val tree = Fixtures.scenario("open")
        for (mode in DenyingReader.Mode.values()) {
            val reader = DenyingReader(listOf(tree), mode)
            val s = collector(tree, reader = reader).sample()
            assertNull(s.overall.value)
        }
        assertNull(collector(tree, reader = ExplodingReader).sample().overall.value)
    }

    // ---- this app's own CPU (diagnostics only) ---------------------------------------------------------------------

    @Test fun appCpuIsNullOnFirstSampleThenShareOfDeviceCapacity() {
        val tree = Fixtures.emptyTree()
        val clock = FakeClock(elapsed = 10_000)
        var cpuMs = 500L
        val c = collector(tree, clock, app = { cpuMs })
        assertNull(c.sample().appCpuPercent)
        clock.elapsed += 1000   // 1 s wall
        cpuMs += 400            // 0.4 CPU-seconds on an 8 CPU device = 5% of capacity
        assertEquals(5.0, c.sample().appCpuPercent!!, 1e-9)
    }
}
