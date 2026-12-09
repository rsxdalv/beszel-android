package dev.beszel.agent.sleepy

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.beszel.agent.runtime.RunStateStore
import dev.beszel.agent.settings.AgentSettings
import java.util.concurrent.TimeUnit

/**
 * SLEEPY scheduling on WorkManager. Nothing of this app is resident between windows; WorkManager (JobScheduler) wakes
 * the process, [WindowWorker] runs one window, the process may die again.
 *
 * Intervals >= 15 min: one unique PERIODIC work (WorkManager's minimum is 15 min; it is flexible, not exact, and is
 * deferred by Doze / App Standby buckets).
 *
 * Intervals < 15 min (5 and 10): WorkManager refuses periodic work below 15 min, so windows are CHAINED one-time
 * requests: each finished window enqueues the next with `initialDelay = interval - elapsed`. Under Doze/standby those
 * jobs are batched into maintenance windows, so the interval is a lower bound, not a promise. A 15-minute WATCHDOG
 * periodic work recreates the chain if it ever breaks (process killed between windows, work cancelled by the
 * system, ...). Alternating two unique names lets a worker enqueue its successor without cancelling itself.
 */
class SleepyScheduler(private val context: Context, private val runState: RunStateStore) {
    private val wm: WorkManager get() = WorkManager.getInstance(context)

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** (Re)applies the schedule for [s]. Replaces whatever was scheduled; periodic work keeps its phase when possible. */
    fun schedule(s: AgentSettings) = apply(s, keepExisting = false)

    /** Makes sure a schedule exists without disturbing a healthy one (boot, app update). */
    fun ensureScheduled(s: AgentSettings) = apply(s, keepExisting = true)

    private fun apply(s: AgentSettings, keepExisting: Boolean) {
        if (s.isSleepyChained) {
            wm.cancelUniqueWork(UNIQUE_PERIODIC)
            enqueueWatchdog(keepExisting)
            if (keepExisting) ensureChain(s) else {
                wm.cancelAllWorkByTag(TAG_CHAIN)
                enqueueChain(s, delayMs = 0, slot = 0)
            }
        } else {
            wm.cancelAllWorkByTag(TAG_CHAIN)
            wm.cancelUniqueWork(UNIQUE_WATCHDOG)
            val req = PeriodicWorkRequest.Builder(WindowWorker::class.java, s.sleepyIntervalMin.toLong(), TimeUnit.MINUTES)
                .setConstraints(network)
                .setInputData(kind(WindowWorker.KIND_PERIODIC))
                .addTag(TAG_ALL)
                .build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC,
                if (keepExisting) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
            // the first window of a periodic work is immediate (constraints permitting)
            if (!keepExisting) runState.nextWindowAtMs = System.currentTimeMillis()
        }
    }

    /** Stops all SLEEPY scheduling (periodic, chain, watchdog, a pending wake-now). A running window is interrupted. */
    fun cancelAll() {
        wm.cancelUniqueWork(UNIQUE_PERIODIC)
        wm.cancelUniqueWork(UNIQUE_WATCHDOG)
        wm.cancelAllWorkByTag(TAG_CHAIN)
        wm.cancelUniqueWork(UNIQUE_WAKE_NOW)
        runState.nextWindowAtMs = 0
    }

    /**
     * Runs a window as soon as possible. No network constraint (without a network the window fails visibly instead of
     * waiting silently). Expedited on Android 12+ (on 11 and below expedited work would need a foreground notification,
     * which this app does not show in SLEEPY mode; the user has the app open anyway, so a normal job starts promptly).
     */
    fun wakeNow() {
        val b = OneTimeWorkRequest.Builder(WindowWorker::class.java)
            .setInputData(kind(WindowWorker.KIND_WAKE_NOW))
            .addTag(TAG_ALL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        wm.enqueueUniqueWork(UNIQUE_WAKE_NOW, ExistingWorkPolicy.REPLACE, b.build())
    }

    /** Called by a finishing chain worker; [currentSlot] is its own slot, the successor uses the other one. */
    fun enqueueNextChain(s: AgentSettings, delayMs: Long, currentSlot: Int) = enqueueChain(s, delayMs, 1 - currentSlot)

    private fun enqueueChain(s: AgentSettings, delayMs: Long, slot: Int) {
        val req = OneTimeWorkRequest.Builder(WindowWorker::class.java)
            .setConstraints(network)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString(WindowWorker.KEY_KIND, WindowWorker.KIND_CHAIN).putInt(WindowWorker.KEY_SLOT, slot).build())
            .addTag(TAG_CHAIN)
            .addTag(TAG_ALL)
            .build()
        wm.enqueueUniqueWork(if (slot == 0) UNIQUE_CHAIN_A else UNIQUE_CHAIN_B, ExistingWorkPolicy.REPLACE, req)
        runState.nextWindowAtMs = System.currentTimeMillis() + delayMs
    }

    private fun enqueueWatchdog(keepExisting: Boolean) {
        val req = PeriodicWorkRequest.Builder(WindowWorker::class.java, 15, TimeUnit.MINUTES)
            .setInputData(kind(WindowWorker.KIND_WATCHDOG))
            .addTag(TAG_ALL)
            .build()
        wm.enqueueUniquePeriodicWork(
            UNIQUE_WATCHDOG,
            if (keepExisting) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.UPDATE,
            req,
        )
    }

    /** Recreates the chain if no chain work is pending or running (used by the watchdog and at boot). */
    fun ensureChain(s: AgentSettings) {
        val alive = wm.getWorkInfosByTag(TAG_CHAIN).get().any { !it.state.isFinished }
        if (!alive) enqueueChain(s, delayMs = s.sleepyIntervalMin * 60_000L, slot = 0)
    }

    /** True if any SLEEPY schedule exists (periodic or chain+watchdog). Blocking: call off the main thread. */
    fun isScheduled(): Boolean {
        val periodic = wm.getWorkInfosForUniqueWork(UNIQUE_PERIODIC).get().any { !it.state.isFinished }
        val chain = wm.getWorkInfosByTag(TAG_CHAIN).get().any { !it.state.isFinished }
        return periodic || chain
    }

    /** Best estimate of the next window (epoch ms), or null if nothing is scheduled. Blocking: call off the main thread. */
    fun nextWindowAtMs(): Long? {
        wm.getWorkInfosForUniqueWork(UNIQUE_PERIODIC).get().firstOrNull { it.state == WorkInfo.State.ENQUEUED }?.let {
            if (it.nextScheduleTimeMillis != Long.MAX_VALUE && it.nextScheduleTimeMillis > 0) return it.nextScheduleTimeMillis
        }
        return runState.nextWindowAtMs.takeIf { it > 0 && isScheduled() }
    }

    private fun kind(k: String) = Data.Builder().putString(WindowWorker.KEY_KIND, k).build()

    companion object {
        const val UNIQUE_PERIODIC = "beszel-sleepy-periodic"
        const val UNIQUE_WATCHDOG = "beszel-sleepy-watchdog"
        const val UNIQUE_CHAIN_A = "beszel-sleepy-chain-a"
        const val UNIQUE_CHAIN_B = "beszel-sleepy-chain-b"
        const val UNIQUE_WAKE_NOW = "beszel-sleepy-wake-now"
        const val TAG_CHAIN = "beszel-sleepy-chain"
        const val TAG_ALL = "beszel-sleepy"
    }
}
