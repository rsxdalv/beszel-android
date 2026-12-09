package dev.beszel.agent

import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.sleepy.SleepyScheduler
import dev.beszel.agent.sleepy.WindowRunner
import dev.beszel.agent.sleepy.WindowWorker
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.agentThreads
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.await
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.hubSettings
import dev.beszel.agent.testutil.initTestWorkManager
import dev.beszel.core.wire.RateBaseline
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WindowWorkerTest {
    private lateinit var hub: FakeHub

    @Before fun setUp() {
        hub = FakeHub()
        initTestWorkManager()
        graph.statsProviderOverride = TestStatsProvider()
    }

    @After fun tearDown() { hub.close() }

    private fun runWorker(kind: String, slot: Int = 0): ListenableWorker.Result {
        val data = Data.Builder().putString(WindowWorker.KEY_KIND, kind).putInt(WindowWorker.KEY_SLOT, slot).build()
        val w = TestListenableWorkerBuilder<WindowWorker>(app()).setInputData(data).build()
        return w.startWork().get()
    }

    private fun sleepy(f: AgentSettings.() -> AgentSettings = { this }) =
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = true) { copy(sleepyMaxWindowSec = 30, sleepyLingerSec = 1).f() })

    @Test fun windowIsServedPersistedAndLeavesNothingRunning() {
        sleepy()
        val r = runWorker(WindowWorker.KIND_PERIODIC)
        assertEquals(ListenableWorker.Result.success(), r)
        val w = graph.runState.lastWindow()!!
        assertEquals("SERVED", w.end)
        assertTrue(w.ok)
        assertTrue(w.dataRequests >= 1)
        assertTrue("side requests are served too", w.requests >= w.dataRequests)
        assertNull(w.error)
        assertEquals("PERIODIC", w.trigger)
        assertEquals(1, graph.runState.windowCount())
        assertTrue(w.durationMs in 0..20_000)
        assertEquals(1, hub.verifiedConnections())
        assertEquals(1, hub.connectionCount)
        assertTrue(hub.connections.single().getDataResponses >= 1)
        await("hub saw the disconnect") { hub.connections.single().closedByPeer }
        assertFalse(graph.bus.state.windowRunning)
        assertFalse(graph.bus.state.serviceRunning)
        await("nothing resident") { agentThreads().none { it.startsWith("beszel-agent") || it.startsWith("beszel-events") } }
        assertEquals("X-Token header is the configured token", hub.token, hub.upgradeRequests.single().getHeader("X-Token"))
    }

    @Test fun rateBaselineIsPersistedAndReusedByTheNextWindow() {
        sleepy()
        assertNull(graph.runState.baseline(System.currentTimeMillis(), Long.MAX_VALUE))
        runWorker(WindowWorker.KIND_PERIODIC)
        val b1 = graph.runState.baseline(System.currentTimeMillis(), 60_000)
        assertNotNull("baseline stored after a window", b1)
        assertNotNull("and parseable", RateBaseline.deserialize(b1!!))
        Thread.sleep(20)
        runWorker(WindowWorker.KIND_PERIODIC)
        val b2 = graph.runState.baseline(System.currentTimeMillis(), 60_000)!!
        assertTrue("baseline moved forward (2nd window seeded and re-saved)", b2 != b1)
        assertEquals(2, graph.runState.windowCount())
        // too old baselines are not used
        assertNull(graph.runState.baseline(System.currentTimeMillis() + 10 * 3_600_000L, 3_600_000L))
    }

    @Test fun invalidConfigurationIsReportedNotThrown() {
        sleepy { copy(token = "") }
        assertEquals(ListenableWorker.Result.success(), runWorker(WindowWorker.KIND_PERIODIC))
        val w = graph.runState.lastWindow()!!
        assertEquals("CONFIG_INVALID", w.end)
        assertTrue(w.error!!.contains("TOKEN"))
        assertEquals(0, hub.connectionCount)
    }

    @Test fun unreachableHubGivesConnectFailedWithoutLeakingTheToken() {
        hub.close()
        sleepy { copy(token = "very-secret-token-value") }
        runWorker(WindowWorker.KIND_PERIODIC)
        val w = graph.runState.lastWindow()!!
        assertEquals("CONNECT_FAILED", w.end)
        assertFalse(w.error.orEmpty().contains("very-secret"))
        assertEquals(0, w.dataRequests)
    }

    @Test fun wrongHubKeyGivesAuthFailed() {
        FakeHub().use { other ->
            sleepy { copy(hubPublicKey = other.authorizedKey) } // hub signs with ITS key, the agent trusts a different one
            runWorker(WindowWorker.KIND_PERIODIC)
        }
        val w = graph.runState.lastWindow()!!
        assertEquals("AUTH_FAILED", w.end)
        assertEquals(0, w.dataRequests)
    }

    @Test fun hubHttp401GivesAuthFailed() {
        hub.rejectWithStatus = 401
        sleepy()
        runWorker(WindowWorker.KIND_PERIODIC)
        assertEquals("AUTH_FAILED", graph.runState.lastWindow()!!.end)
    }

    @Test fun staleWorkAfterModeSwitchOrDisableDoesNothing() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true))
        runWorker(WindowWorker.KIND_PERIODIC)
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = false))
        runWorker(WindowWorker.KIND_PERIODIC)
        runWorker(WindowWorker.KIND_CHAIN)
        assertNull(graph.runState.lastWindow())
        assertEquals(0, hub.connectionCount)
        // wake now ignores the enabled flag but not the mode
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true))
        runWorker(WindowWorker.KIND_WAKE_NOW)
        assertEquals(0, hub.connectionCount)
    }

    @Test fun chainWorkerQueuesTheNextWindowInTheOtherSlotWithTheRemainingInterval() {
        sleepy { copy(sleepyIntervalMin = 5) }
        runWorker(WindowWorker.KIND_CHAIN, slot = 0)
        assertEquals("SERVED", graph.runState.lastWindow()!!.end)
        val wm = WorkManager.getInstance(app())
        val next = wm.getWorkInfosForUniqueWork(SleepyScheduler.UNIQUE_CHAIN_B).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, next.state)
        assertTrue(SleepyScheduler.TAG_CHAIN in next.tags)
        val delayMin = next.initialDelayMillis / 60_000.0
        assertTrue("delay ~5 min minus the window time, was $delayMin", delayMin in 4.0..5.0)
        // and the one after that goes back to slot A
        runWorker(WindowWorker.KIND_CHAIN, slot = 1)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfosForUniqueWork(SleepyScheduler.UNIQUE_CHAIN_A).get().single().state)
    }

    @Test fun chainContinuesEvenWhenTheWindowFails() {
        hub.close()
        sleepy { copy(sleepyIntervalMin = 10) }
        runWorker(WindowWorker.KIND_CHAIN, slot = 0)
        assertEquals("CONNECT_FAILED", graph.runState.lastWindow()!!.end)
        assertEquals(1, WorkManager.getInstance(app()).getWorkInfosByTag(SleepyScheduler.TAG_CHAIN).get().count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test fun chainStopsWhenSchedulingWasTurnedOffDuringTheWindow() {
        sleepy { copy(sleepyIntervalMin = 5, enabled = false) }
        runWorker(WindowWorker.KIND_CHAIN)
        assertTrue(WorkManager.getInstance(app()).getWorkInfosByTag(SleepyScheduler.TAG_CHAIN).get().none { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test fun watchdogRunsNoWindowButRepairsTheChain() {
        sleepy { copy(sleepyIntervalMin = 5) }
        assertEquals(ListenableWorker.Result.success(), runWorker(WindowWorker.KIND_WATCHDOG))
        assertEquals(0, hub.connectionCount)
        assertEquals(1, WorkManager.getInstance(app()).getWorkInfosByTag(SleepyScheduler.TAG_CHAIN).get().count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test fun runnerCancelAbortsARunningWindowAndReportsInterrupted() {
        hub.dataRequests = 0 // the hub never asks for data: the window would last until its maximum
        sleepy { copy(sleepyMaxWindowSec = 60) }
        val runner = WindowRunner(graph)
        var result: dev.beszel.agent.runtime.StoredWindow? = null
        val t = Thread { result = runner.run("PERIODIC") }
        t.start()
        await("window connected") { hub.verifiedConnections() >= 1 }
        await("window flagged running") { graph.bus.state.windowRunning }
        runner.cancel()
        t.join(10_000)
        assertFalse(t.isAlive)
        assertEquals("INTERRUPTED", result!!.end)
        assertFalse(graph.bus.state.windowRunning)
        assertEquals("INTERRUPTED", graph.runState.lastWindow()!!.end)
    }

    @Test fun onlyOneWindowRunsAtATime() {
        hub.dataRequests = 0
        sleepy { copy(sleepyMaxWindowSec = 60) }
        val runner = WindowRunner(graph)
        var first: dev.beszel.agent.runtime.StoredWindow? = null
        val t = Thread { first = runner.run("PERIODIC") }
        t.start()
        await("first window connected") { hub.verifiedConnections() >= 1 }
        assertNull("second window is skipped, not run in parallel", WindowRunner(graph).run("WAKE_NOW"))
        assertEquals(1, hub.connectionCount)
        runner.cancel()
        t.join(10_000)
        assertNotNull(first)
    }

    @Test fun deviceNameOverrideIsWhatTheHubGetsToSee() {
        val provider = TestStatsProvider("Pixel-Test")
        graph.statsProviderOverride = provider
        sleepy { copy(deviceName = "kitchen-tablet") }
        val agent = graph.agentFactory.create(graph.settings.load())
        // the factory wraps the provider: the hub shows DeviceInfo.hostname
        val cfg = graph.agentFactory.config(graph.settings.load())
        assertEquals("kitchen-tablet", cfg.systemName)
        assertEquals("kitchen-tablet", graph.agentFactory.provider(graph.settings.load()).deviceInfo().hostname)
        assertEquals("Pixel-Test", provider.deviceInfo().hostname)
        assertNotNull(agent)
    }
}
