package dev.beszel.agent.sleepy

import dev.beszel.agent.runtime.AppGraph
import dev.beszel.agent.runtime.ConfigException
import dev.beszel.agent.runtime.DiagnosticsText
import dev.beszel.agent.runtime.StoredWindow
import dev.beszel.agent.settings.RunMode
import dev.beszel.core.BeszelAgent
import dev.beszel.core.WindowOptions
import dev.beszel.core.wire.RateBaseline
import java.util.concurrent.Semaphore

/**
 * Runs ONE awake window (connect -> serve the hub's requests -> disconnect) and persists what the UI needs:
 * the result, the rate baseline for the next window and the diagnostics text. Blocks the calling thread; call it from
 * a WorkManager worker thread only. Leaves nothing running when it returns.
 */
class WindowRunner(private val graph: AppGraph, private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile private var agent: BeszelAgent? = null
    @Volatile private var cancelled = false

    /** Aborts a running window (the worker was stopped by the system or the user turned scheduling off). */
    fun cancel() {
        cancelled = true
        agent?.stop(1_000)
    }

    /** Returns the stored result, or null if another window was already running in this process (nothing was done). */
    fun run(trigger: String): StoredWindow? {
        if (!BUSY.tryAcquire()) return null
        try {
            val started = clock()
            val settings = graph.settings.load()
            if (settings.mode != RunMode.SLEEPY) {
                return finish(StoredWindow(started, "SKIPPED", 0, 0, 0, "mode is not SLEEPY", trigger), persist = false)
            }
            val a = try {
                graph.agentFactory.create(settings)
            } catch (e: ConfigException) {
                return finish(StoredWindow(started, "CONFIG_INVALID", 0, 0, 0, e.message, trigger))
            }
            agent = a
            val maxAgeMs = maxOf(60L * 60_000, 3L * settings.sleepyIntervalMin * 60_000)
            graph.runState.baseline(started, maxAgeMs)?.let { RateBaseline.deserialize(it) }?.let { a.seedBaseline(it) }
            graph.bus.update { copy(windowRunning = true) }
            val opts = WindowOptions(
                maxDurationMs = settings.sleepyMaxWindowSec * 1000L,
                lingerAfterLastRequestMs = settings.sleepyLingerSec * 1000L,
                minDataRequests = 1,
            )
            val r = try {
                a.runWindow(opts)
            } finally {
                graph.bus.update { copy(windowRunning = false) }
            }
            a.rateBaseline()?.let { graph.runState.saveBaseline(it.serialize(), clock()) }
            graph.liveDiagnostics()?.let { graph.runState.saveDiagnostics(DiagnosticsText.lines(it), clock()) }
            val end = if (cancelled && r.end.name == "CANCELLED") "INTERRUPTED" else r.end.name
            return finish(StoredWindow(started, end, r.dataRequestsServed, r.requestsServed, r.durationMs, r.error, trigger))
        } finally {
            agent = null
            BUSY.release()
        }
    }

    private fun finish(w: StoredWindow, persist: Boolean = true): StoredWindow {
        if (persist) {
            graph.runState.saveWindow(w)
            graph.bus.update { copy(windowsFinished = windowsFinished + 1) }
        }
        return w
    }

    private companion object {
        /** One window at a time per process: two connections with the same token would fight each other at the hub. */
        val BUSY = Semaphore(1)
    }
}
