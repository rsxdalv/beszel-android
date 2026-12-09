package dev.beszel.agent.testutil

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.beszel.agent.BeszelApp
import dev.beszel.agent.runtime.AppGraph
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.core.BatteryReading
import dev.beszel.core.BatteryState
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.DiskUsage
import dev.beszel.core.NetIfaceCounters
import dev.beszel.core.StatsProvider
import java.util.concurrent.atomic.AtomicInteger

/** Deterministic provider (no /proc access); counters grow per sample so rates exist from the second sample on. */
class TestStatsProvider(var hostname: String = "Pixel-Test") : StatsProvider {
    val samples = AtomicInteger()
    override fun deviceInfo() = DeviceInfo(
        hostname = hostname, osName = "Android 14 (API 34)", kernel = "5.10.0", arch = "arm64", cpuModel = "Test SoC",
        cores = 8, threads = 8, memoryTotalBytes = 8L shl 30, deviceModel = "Google Pixel 7",
    )

    override fun sample(): DeviceSnapshot {
        val n = samples.incrementAndGet().toLong()
        val gib = 1L shl 30
        return DeviceSnapshot(
            timestampMs = System.currentTimeMillis(), uptimeSeconds = 1000 + n, cpuPercent = 12.5,
            memTotalBytes = 8 * gib, memUsedBytes = 3 * gib,
            disks = listOf(DiskUsage("data", "/data", 128 * gib, 64 * gib)),
            network = listOf(NetIfaceCounters("total", 1_000_000 * n, 500_000 * n)),
            battery = BatteryReading(87, BatteryState.DISCHARGING, 30.0),
        )
    }
}

fun app(): BeszelApp = ApplicationProvider.getApplicationContext<Application>() as BeszelApp
val graph: AppGraph get() = app().graph

/** Fresh deterministic WorkManager (synchronous executors; periodic/delayed work is driven by the TestDriver). */
fun initTestWorkManager() {
    val config = Configuration.Builder()
        .setMinimumLoggingLevel(android.util.Log.DEBUG)
        .setExecutor(SynchronousExecutor())
        .setTaskExecutor(SynchronousExecutor())
        .build()
    WorkManagerTestInitHelper.initializeTestWorkManager(app(), config)
}

fun hubSettings(
    hub: FakeHub,
    mode: RunMode = RunMode.ALWAYS_ON,
    enabled: Boolean = false,
    f: AgentSettings.() -> AgentSettings = { this },
) = AgentSettings(hubUrl = hub.url, token = hub.token, hubPublicKey = hub.authorizedKey, mode = mode, enabled = enabled).f()

/** Polls [cond] until true (no fixed sleeps in tests: wait on the condition, fail with [what] on timeout). */
fun await(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) {
        if (System.nanoTime() > end) throw AssertionError("timed out after $timeoutMs ms waiting for: $what")
        Thread.sleep(20)
    }
}

/** Names of live threads that belong to the agent (supervisor, event delivery, OkHttp, fake hub timers excluded). */
fun agentThreads(): List<String> = Thread.getAllStackTraces().keys
    .filter { it.isAlive }
    .map { it.name }
    .filter { it.startsWith("beszel-agent") || it.startsWith("beszel-events") || it.startsWith("OkHttp") }
