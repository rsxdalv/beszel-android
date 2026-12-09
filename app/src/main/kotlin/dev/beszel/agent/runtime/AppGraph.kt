package dev.beszel.agent.runtime

import android.app.Application
import dev.beszel.agent.collect.AndroidStatsProvider
import dev.beszel.agent.collect.CollectorDiagnostics
import dev.beszel.agent.settings.SettingsStore
import dev.beszel.agent.sleepy.SleepyScheduler
import dev.beszel.core.StatsProvider

/**
 * Tiny hand-written service locator (one per process, owned by [dev.beszel.agent.BeszelApp]). Everything the
 * service, worker, receiver and activity share goes through here, so tests can swap the pieces.
 */
class AppGraph(val app: Application) {
    val settings = SettingsStore(app)
    val runState = RunStateStore(app)
    val bus = StatusBus()
    val agentFactory = AgentFactory(this)
    val scheduler by lazy { SleepyScheduler(app, runState) }
    val controller by lazy { dev.beszel.agent.AgentController(this) }

    /** Tests replace this to avoid reading /proc; production uses [androidProvider]. */
    @Volatile
    var statsProviderOverride: StatsProvider? = null

    private val androidProviderDelegate = lazy { AndroidStatsProvider(app) }
    val androidProvider: AndroidStatsProvider by androidProviderDelegate

    /** One provider per process: its CPU/network counters keep state between samples. */
    fun statsProvider(): StatsProvider = statsProviderOverride ?: androidProvider

    /** Provenance of the last sample taken in this process, or null if none happened yet. */
    fun liveDiagnostics(): CollectorDiagnostics? =
        if (androidProviderDelegate.isInitialized()) androidProvider.diagnostics.takeIf { it.metrics.isNotEmpty() } else null
}
