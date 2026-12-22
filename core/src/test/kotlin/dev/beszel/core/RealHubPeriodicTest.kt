package dev.beszel.core

import com.google.gson.JsonObject
import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.testutil.HubAdmin
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SLEEPY windows against a "Beszel Droid" hub (the fork that understands X-Beszel-Checkin). Start that hub with
 * CHECKIN_GRACE_FACTOR=1 CHECKIN_GRACE_SLACK=0s so "overdue" happens after one interval, then run with
 * BESZEL_DROID_HUB=1. Optional BESZEL_HUB_RESTART_CMD checks that the schedule survives a hub restart.
 */
@Tag("hub")
class RealHubPeriodicTest {
    @Test fun sleepingPhoneStaysUpUntilItMissesACheckin() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("BESZEL_DROID_HUB") == "1", "BESZEL_DROID_HUB=1 not set")
        var hub = HubAdmin()
        val token = UUID.randomUUID().toString()
        val id = hub.createSystem("droid-${token.take(6)}", wsToken = token)
        val dir = Files.createTempDirectory("beszel-droid").toFile()
        val agent = BeszelAgent(
            AgentConfig(hubUrl = System.getenv("BESZEL_HUB_URL")!!, token = token, hubPublicKeys = hub.publicKey(),
                hubHeaders = listOf("X-Beszel-Checkin" to "60"), dataDir = dir),
            FakeStatsProvider(),
        )
        fun status() = hub.system(id).get("status").asString
        fun window() {
            val r = agent.runWindow(WindowOptions(maxDurationMs = 30_000, lingerAfterLastRequestMs = 2_000))
            assertEquals(1, r.dataRequestsServed, "window: $r")
        }
        try {
            // a time-window alert: "battery below 90% for 10 minutes" (the fake battery is at 87%)
            val owner = hub.system(id).getAsJsonArray("users")[0].asString
            val alertId = hub.call("POST", "/api/collections/alerts/records", JsonObject().apply {
                addProperty("system", id); addProperty("user", owner); addProperty("name", "Battery")
                addProperty("value", 90); addProperty("min", 10)
            }).get("id").asString

            window()
            val first = System.currentTimeMillis()
            hub.await(10_000, "hub up") { status().takeIf { it == "up" } }
            val info = hub.system(id).getAsJsonObject("info")
            assertEquals(60, info.get("ci").asInt)
            assertTrue(info.get("lc").asLong > 0)
            hub.await(10_000, "windowed alert fired from one sample") {
                hub.call("GET", "/api/collections/alerts/records").getAsJsonArray("items")
                    .map { it.asJsonObject }.firstOrNull { it.get("id").asString == alertId && it.get("triggered").asBoolean }
            }

            // a stock hub marks the system down ~5 s after the disconnect
            Thread.sleep(20_000)
            assertEquals("up", status(), "sleeping phone must stay up")

            val restart = System.getenv("BESZEL_HUB_RESTART_CMD")
            if (!restart.isNullOrBlank()) {
                assertEquals(0, ProcessBuilder("sh", "-c", restart).inheritIO().start().waitFor(), "hub restart")
                hub = HubAdmin()
                Thread.sleep(20_000) // past the hub's 11 s reconnect wait
                assertEquals("up", status(), "schedule must survive a hub restart")
            }

            hub.await(150_000, "overdue -> down") { status().takeIf { it == "down" } }
            val downAfter = (System.currentTimeMillis() - first) / 1000
            println("[droid] marked down ${downAfter}s after the only check-in (interval 60s)")
            assertTrue(downAfter >= 55, "went down too early: ${downAfter}s")

            window()
            hub.await(10_000, "back up") { status().takeIf { it == "up" } }
            assertEquals(2, hub.latestStats(id, 10).size, "one sample per window")
        } finally { agent.stop(); hub.deleteSystem(id); dir.deleteRecursively() }
    }
}
