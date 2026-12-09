package dev.beszel.agent

import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.sleepy.SleepyScheduler
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.await
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.hubSettings
import dev.beszel.agent.testutil.initTestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepySchedulerTest {
    private lateinit var hub: FakeHub
    private val wm get() = WorkManager.getInstance(app())
    private val sched get() = graph.scheduler

    @Before fun setUp() {
        hub = FakeHub()
        initTestWorkManager()
        graph.statsProviderOverride = TestStatsProvider()
    }

    @After fun tearDown() { hub.close() }

    private fun sleepy(min: Int, enabled: Boolean = true) = hubSettings(hub, RunMode.SLEEPY, enabled) { copy(sleepyIntervalMin = min) }

    private fun infos(unique: String): List<WorkInfo> = wm.getWorkInfosForUniqueWork(unique).get()
    private fun active(unique: String) = infos(unique).filter { !it.state.isFinished }
    private fun activeChain() = wm.getWorkInfosByTag(SleepyScheduler.TAG_CHAIN).get().filter { !it.state.isFinished }

    // ------------------------------------------------------------------------------------------ periodic

    @Test fun periodicWorkIsEnqueuedWithNetworkConstraintAndRequestedInterval() {
        sched.schedule(sleepy(30))
        val w = active(SleepyScheduler.UNIQUE_PERIODIC).single()
        assertEquals(30L, TimeUnit.MILLISECONDS.toMinutes(w.periodicityInfo!!.repeatIntervalMillis))
        assertEquals(NetworkType.CONNECTED, w.constraints.requiredNetworkType)
        assertTrue(SleepyScheduler.TAG_ALL in w.tags)
        // not chained mode: no chain, no watchdog
        assertTrue(activeChain().isEmpty())
        assertTrue(active(SleepyScheduler.UNIQUE_WATCHDOG).isEmpty())
        assertTrue(sched.isScheduled())
    }

    @Test fun fifteenMinutesIsStillPeriodicAndTheMinimum() {
        sched.schedule(sleepy(15))
        assertEquals(15L, TimeUnit.MILLISECONDS.toMinutes(active(SleepyScheduler.UNIQUE_PERIODIC).single().periodicityInfo!!.repeatIntervalMillis))
    }

    @Test fun intervalChangeReplacesTheSingleUniqueWork() {
        sched.schedule(sleepy(30))
        sched.schedule(sleepy(60))
        val w = active(SleepyScheduler.UNIQUE_PERIODIC)
        assertEquals(1, w.size)
        assertEquals(60L, TimeUnit.MILLISECONDS.toMinutes(w.single().periodicityInfo!!.repeatIntervalMillis))
    }

    @Test fun cancelAllRemovesEverything() {
        sched.schedule(sleepy(30))
        sched.cancelAll()
        assertFalse(sched.isScheduled())
        assertTrue(active(SleepyScheduler.UNIQUE_PERIODIC).isEmpty())
        sched.schedule(sleepy(5))
        sched.cancelAll()
        assertFalse(sched.isScheduled())
        assertTrue(activeChain().isEmpty())
        assertTrue(active(SleepyScheduler.UNIQUE_WATCHDOG).isEmpty())
    }

    // ---------------------------------------------------------------------- < 15 min: chained + watchdog

    @Test fun belowFifteenMinutesUsesChainedWorkPlusAFifteenMinuteWatchdog() {
        sched.schedule(sleepy(5))
        assertTrue("no periodic work below 15 minutes", active(SleepyScheduler.UNIQUE_PERIODIC).isEmpty())
        val chain = activeChain().single()
        assertEquals(NetworkType.CONNECTED, chain.constraints.requiredNetworkType)
        val wd = active(SleepyScheduler.UNIQUE_WATCHDOG).single()
        assertEquals(15L, TimeUnit.MILLISECONDS.toMinutes(wd.periodicityInfo!!.repeatIntervalMillis))
        assertTrue(sched.isScheduled())
    }

    @Test fun switchingBetweenChainedAndPeriodicCancelsTheOtherForm() {
        sched.schedule(sleepy(5))
        sched.schedule(sleepy(30))
        assertTrue(activeChain().isEmpty())
        assertTrue(active(SleepyScheduler.UNIQUE_WATCHDOG).isEmpty())
        assertEquals(1, active(SleepyScheduler.UNIQUE_PERIODIC).size)
        sched.schedule(sleepy(10))
        assertTrue(active(SleepyScheduler.UNIQUE_PERIODIC).isEmpty())
        assertEquals(1, activeChain().size)
    }

    @Test fun watchdogRecreatesALostChainButLeavesAHealthyOneAlone() {
        sched.schedule(sleepy(10))
        val first = activeChain().single().id
        sched.ensureChain(sleepy(10))
        assertEquals("healthy chain untouched", first, activeChain().single().id)
        wm.cancelAllWorkByTag(SleepyScheduler.TAG_CHAIN) // chain broke (process killed between windows, ...)
        assertTrue(activeChain().isEmpty())
        sched.ensureChain(sleepy(10))
        assertEquals(1, activeChain().size)
    }

    // ----------------------------------------------------------------------------------------- reboot / boot

    @Test fun bootRecreatesAMissingScheduleAndKeepsAnExistingOne() {
        graph.settings.save(sleepy(30))
        graph.controller.onBootOrUpdate(isBoot = true) // nothing scheduled yet (e.g. work database lost)
        val id = active(SleepyScheduler.UNIQUE_PERIODIC).single().id
        graph.controller.onBootOrUpdate(isBoot = true) // idempotent: KEEP, same work id
        assertEquals(id, active(SleepyScheduler.UNIQUE_PERIODIC).single().id)
    }

    @Test fun bootDoesNothingWhenTheUserDisabledScheduling() {
        graph.settings.save(sleepy(30, enabled = false))
        graph.controller.onBootOrUpdate(isBoot = true)
        assertFalse(sched.isScheduled())
    }

    @Test fun workManagerPersistsAcrossRebootsViaItsOwnBootPermission() {
        // WorkManager restores its jobs after a reboot by itself (JobScheduler jobs are persisted, plus its own
        // RescheduleReceiver); the app only has to hold RECEIVE_BOOT_COMPLETED. Cannot reboot a Robolectric VM.
        val pi = app().packageManager.getPackageInfo(app().packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
        assertTrue(pi.requestedPermissions!!.contains(android.Manifest.permission.RECEIVE_BOOT_COMPLETED))
    }

    // -------------------------------------------------------------------------------- mode switch (controller)

    @Test fun modeSwitchStopsTheServiceAndSchedulesTheWorkAndBack() {
        // ALWAYS_ON enabled -> service started, nothing scheduled
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true))
        sched.schedule(sleepy(30)) // leftover from an earlier SLEEPY phase
        graph.controller.reconcile()
        assertFalse("SLEEPY work cancelled by ALWAYS_ON", sched.isScheduled())
        val started = shadowOf(app()).nextStartedService
        assertEquals("dev.beszel.agent.service.AgentService", started.component!!.className)
        assertEquals("dev.beszel.agent.action.START", started.action)

        // -> SLEEPY: service stopped, work scheduled
        graph.settings.update { copy(mode = RunMode.SLEEPY, sleepyIntervalMin = 30) }
        graph.controller.reconcile()
        assertEquals("dev.beszel.agent.service.AgentService", shadowOf(app()).nextStoppedService.component!!.className)
        assertEquals(30L, TimeUnit.MILLISECONDS.toMinutes(active(SleepyScheduler.UNIQUE_PERIODIC).single().periodicityInfo!!.repeatIntervalMillis))

        // -> ALWAYS_ON again: work cancelled again, service started again
        graph.settings.update { copy(mode = RunMode.ALWAYS_ON) }
        graph.controller.reconcile()
        assertFalse(sched.isScheduled())
        assertNotNull(shadowOf(app()).nextStartedService)
    }

    @Test fun disableStopsEverythingInBothModes() {
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = true))
        graph.controller.reconcile()
        assertTrue(sched.isScheduled())
        graph.controller.disable()
        assertFalse(sched.isScheduled())
        assertFalse(graph.settings.load().enabled)
    }

    @Test fun enableRejectsInvalidSettingsAndChangesNothing() {
        graph.settings.save(AgentSettings(hubUrl = "nope", mode = RunMode.SLEEPY))
        val v = graph.controller.enable()
        assertFalse(v.ok)
        assertFalse(graph.settings.load().enabled)
        assertFalse(sched.isScheduled())
    }

    // ---------------------------------------------------------------------------------------------- wake now

    @Test fun wakeNowRunsAWindowImmediatelyWithoutNetworkConstraint() {
        graph.settings.save(sleepy(30, enabled = false)) // scheduling does not have to be on for "Wake now"
        assertTrue(graph.controller.wakeNow())
        // the test WorkManager ran it on the calling thread (no constraints => eligible at once)
        val w = infos(SleepyScheduler.UNIQUE_WAKE_NOW).single()
        assertEquals(WorkInfo.State.SUCCEEDED, w.state)
        assertEquals(1, hub.verifiedConnections())
        val last = graph.runState.lastWindow()!!
        assertEquals("SERVED", last.end)
        assertEquals("WAKE_NOW", last.trigger)
        assertFalse("wake-now does not create a schedule", sched.isScheduled())
    }

    @Test fun wakeNowIsRefusedInAlwaysOnMode() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON))
        assertFalse(graph.controller.wakeNow())
        assertTrue(infos(SleepyScheduler.UNIQUE_WAKE_NOW).isEmpty())
    }

    // ----------------------------------------------------- periodic run through the (test) job scheduler

    @Test fun periodicWorkRunsAWindowOnceItsConstraintsAreMetAndPersistsTheResult() {
        graph.settings.save(sleepy(30))
        sched.schedule(graph.settings.load())
        val id = active(SleepyScheduler.UNIQUE_PERIODIC).single().id
        assertEquals("waits for the network", 0, hub.connectionCount)
        WorkManagerTestInitHelper.getTestDriver(app())!!.setAllConstraintsMet(id)
        await("window ran") { graph.runState.lastWindow() != null }
        assertEquals("SERVED", graph.runState.lastWindow()!!.end)
        assertEquals("PERIODIC", graph.runState.lastWindow()!!.trigger)
        assertEquals("rescheduled for the next period", WorkInfo.State.ENQUEUED, active(SleepyScheduler.UNIQUE_PERIODIC).single().state)
        assertTrue("estimate of the next window is in the future", graph.runState.nextWindowAtMs > System.currentTimeMillis())
    }
}
