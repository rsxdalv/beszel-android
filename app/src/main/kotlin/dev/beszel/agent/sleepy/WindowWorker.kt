package dev.beszel.agent.sleepy

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.beszel.agent.graph
import dev.beszel.agent.settings.RunMode

/**
 * SLEEPY mode worker. One class, four jobs (input `kind`):
 *  - PERIODIC  : run a window (WorkManager periodic work, interval >= 15 min).
 *  - CHAIN     : run a window, then enqueue the next one (intervals < 15 min; see [SleepyScheduler]).
 *  - WATCHDOG  : (15 min periodic, chained mode only) re-create the chain if it was lost; runs no window.
 *  - WAKE_NOW  : run a window immediately (user button).
 *
 * Plain [Worker]: `runWindow` blocks, which is exactly what a worker thread is for. No foreground notification, no
 * service: JobScheduler keeps the CPU awake while this runs (a window is ~2-5 s, capped by "maximum window").
 */
class WindowWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val runner = WindowRunner(context.graph)

    override fun doWork(): Result {
        val g = applicationContext.graph
        val kind = inputData.getString(KEY_KIND) ?: KIND_PERIODIC
        val s = g.settings.load()
        val sleepyOn = s.mode == RunMode.SLEEPY && s.enabled

        if (kind == KIND_WATCHDOG) {
            if (sleepyOn && s.isSleepyChained) g.scheduler.ensureChain(s)
            return Result.success()
        }
        // Stale work after a mode switch / disable: do nothing (the scheduler also cancels it, this is the safety net).
        if (kind != KIND_WAKE_NOW && !sleepyOn) return Result.success()
        if (kind == KIND_WAKE_NOW && s.mode != RunMode.SLEEPY) return Result.success()

        val t0 = System.currentTimeMillis()
        try {
            runner.run(kind)
        } finally {
            if (kind == KIND_CHAIN && !isStopped) {
                val now = g.settings.load()
                if (now.mode == RunMode.SLEEPY && now.enabled && now.isSleepyChained) {
                    val delay = (now.sleepyIntervalMin * 60_000L - (System.currentTimeMillis() - t0)).coerceAtLeast(0)
                    g.scheduler.enqueueNextChain(now, delay, inputData.getInt(KEY_SLOT, 0))
                }
            } else if (kind == KIND_PERIODIC) {
                g.runState.nextWindowAtMs = System.currentTimeMillis() + s.sleepyIntervalMin * 60_000L
            }
        }
        return Result.success()
    }

    override fun onStopped() {
        runner.cancel()
    }

    companion object {
        const val KEY_KIND = "kind"
        const val KEY_SLOT = "slot"
        const val KIND_PERIODIC = "PERIODIC"
        const val KIND_CHAIN = "CHAIN"
        const val KIND_WATCHDOG = "WATCHDOG"
        const val KIND_WAKE_NOW = "WAKE_NOW"
    }
}
