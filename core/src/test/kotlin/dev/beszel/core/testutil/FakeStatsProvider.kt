package dev.beszel.core.testutil

import dev.beszel.core.BatteryReading
import dev.beszel.core.BatteryState
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.DiskUsage
import dev.beszel.core.NetIfaceCounters
import dev.beszel.core.StatsProvider
import java.util.concurrent.atomic.AtomicInteger

/** Deterministic provider: counters grow by fixed steps per sample. */
class FakeStatsProvider(
    private val clock: () -> Long = System::currentTimeMillis,
    val info: DeviceInfo = DeviceInfo(
        hostname = "Pixel-Test", osName = "Android 14 (API 34)", kernel = "5.10.177-android13", arch = "arm64",
        cpuModel = "Test SoC", cores = 8, threads = 8, memoryTotalBytes = 8L * 1024 * 1024 * 1024, deviceModel = "Google Pixel 7",
    ),
) : StatsProvider {
    val samples = AtomicInteger()
    @Volatile var failNext = false
    @Volatile var sampleDelayMs = 0L

    override fun deviceInfo(): DeviceInfo = info

    override fun sample(): DeviceSnapshot {
        if (sampleDelayMs > 0) Thread.sleep(sampleDelayMs)
        if (failNext) { failNext = false; throw IllegalStateException("boom") }
        val n = samples.incrementAndGet().toLong()
        val gib = 1024L * 1024 * 1024
        return DeviceSnapshot(
            timestampMs = clock(),
            uptimeSeconds = 86_400 + n,
            cpuPercent = 12.345,
            cpuPerCore = listOf(10, 20, 30, 40, 50, 60, 70, 80),
            loadAvg = listOf(0.5, 0.75, 1.0),
            memTotalBytes = 8 * gib,
            memUsedBytes = 3 * gib,
            memBuffCacheBytes = 2 * gib,
            swapTotalBytes = 2 * gib,
            swapUsedBytes = gib / 2,
            disks = listOf(
                DiskUsage("data", "/data", 128 * gib, 64 * gib, readBytesTotal = 1_000_000 * n, writeBytesTotal = 500_000 * n),
                DiskUsage("sdcard", "/storage/emulated/0", 64 * gib, 16 * gib),
            ),
            network = listOf(
                NetIfaceCounters("wlan0", rxBytesTotal = 10_000_000 + 2_000_000 * n, txBytesTotal = 1_000_000 + 1_000_000 * n),
                NetIfaceCounters("rmnet_data0", rxBytesTotal = 5_000, txBytesTotal = 3_000),
            ),
            temperaturesC = mapOf("cpu-thermal" to 41.234, "battery" to 30.0),
            battery = BatteryReading(87, BatteryState.DISCHARGING, 30.0),
            wifiRssiDbm = mapOf("wlan0" to -55),
        )
    }
}
