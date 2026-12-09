package dev.beszel.core

import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.testutil.HubAdmin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Integration tests against a REAL Beszel hub (v0.21.2). Only run when BESZEL_HUB_URL is set
 * (see docs/CORE_API.md for how to start one). Each test creates and deletes its own system.
 */
@Tag("hub")
class RealHubWebSocketTest {
    private lateinit var hub: HubAdmin
    private lateinit var hubKey: String
    private lateinit var dataDir: File
    private val created = ArrayList<String>()

    @BeforeEach fun setUp() {
        hub = HubAdmin()
        hubKey = hub.publicKey()
        dataDir = Files.createTempDirectory("beszel-core-test").toFile()
    }

    @AfterEach fun tearDown() {
        created.forEach { hub.deleteSystem(it) }
        dataDir.deleteRecursively()
    }

    private fun newSystem(label: String): Pair<String, String> {
        val token = UUID.randomUUID().toString()
        val id = hub.createSystem("core-test-$label-${token.take(6)}", wsToken = token)
        created += id
        return id to token
    }

    private fun config(token: String, key: String = hubKey, seed: String? = null) = AgentConfig(
        hubUrl = System.getenv("BESZEL_HUB_URL")!!,
        token = token,
        hubPublicKeys = key,
        dataDir = dataDir,
        fingerprintSeed = seed,
        logger = AgentLogger { l, m, e -> if (l >= AgentLogger.Level.INFO) println("[agent] $l $m ${e ?: ""}") },
    )

    @Test fun alwaysOnAgentRegistersHubShowsUpAndStoresSaneStats() {
        val (sysId, token) = newSystem("always")
        val provider = FakeStatsProvider()
        val agent = BeszelAgent(config(token), provider)
        agent.start()
        try {
            hub.await(20_000, "agent CONNECTED") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
            val up = hub.await(30_000, "hub status up") { hub.system(sysId).takeIf { it.get("status").asString == "up" } }
            val info = up.getAsJsonObject("info")
            assertEquals("0.21.2", info.get("v").asString)
            assertEquals(2, info.get("ct").asInt, "ConnectionType must be WebSocket(2)")
            assertEquals(8, info.get("t").asInt)
            assertEquals(12.35, info.get("cpu").asDouble, 0.001) // 12.345 -> 2 decimals (Go agent rounds half away)
            assertEquals(37.5, info.get("mp").asDouble, 0.001)
            assertEquals(50.0, info.get("dp").asDouble, 0.001)
            assertEquals(87, info.getAsJsonArray("bat")[0].asInt)
            assertEquals(4, info.getAsJsonArray("bat")[1].asInt) // discharging

            val stats = hub.await(15_000, "stats record") { hub.latestStats(sysId).firstOrNull() }.getAsJsonObject("stats")
            assertEquals(12.35, stats.get("cpu").asDouble, 0.001)
            assertEquals(8.0, stats.get("m").asDouble, 0.001)       // GB
            assertEquals(3.0, stats.get("mu").asDouble, 0.001)
            assertEquals(128.0, stats.get("d").asDouble, 0.001)
            assertEquals(64.0, stats.get("du").asDouble, 0.001)
            val mem = stats.getAsJsonArray("mem")
            assertEquals(8L * 1024 * 1024 * 1024, mem[0].asLong)
            assertEquals(3L * 1024 * 1024 * 1024, mem[1].asLong)
            assertEquals(41.23, stats.getAsJsonObject("t").get("cpu-thermal").asDouble, 0.001)
            assertEquals(8, stats.getAsJsonArray("cpus").size()) // Uint8Slice JSON -> array of numbers
            assertEquals(0.75, stats.getAsJsonArray("la")[1].asDouble, 0.001)
            assertEquals(-55, stats.getAsJsonObject("wf").get("wlan0").asInt)
            // first sample: no rate -> no bandwidth key / zero
            val b = stats.getAsJsonArray("b")
            assertTrue(b == null || (b[0].asLong == 0L && b[1].asLong == 0L))
            // extra filesystem (sdcard) arrives as efs
            assertEquals(64.0, stats.getAsJsonObject("efs").getAsJsonObject("sdcard").get("d").asDouble, 0.001)

            // static details come with the first response (hub asks IncludeDetails)
            val details = hub.await(10_000, "details") { hub.details(sysId) }
            assertEquals("Pixel-Test", details.get("hostname").asString)
            assertEquals("Test SoC", details.get("cpu").asString)
            assertEquals(8, details.get("threads").asInt)
            assertEquals(8L * 1024 * 1024 * 1024, details.get("memory").asLong)
            assertEquals("arm64", details.get("arch").asString)

            // the hub bound the token to our fingerprint
            val fp = hub.fingerprintRecord(sysId)!!.get("fingerprint").asString
            assertEquals(48, fp.length)
            assertEquals(fp, File(dataDir, "fingerprint").readText().trim())
            assertTrue(agent.status.dataRequestsServed >= 1)
            assertNotNull(agent.status.lastDataServedAtMs)
        } finally {
            agent.stop()
        }
        assertEquals(ConnectionState.DISCONNECTED, agent.status.state)
    }

    @Test fun windowModeConnectsServesDisconnectsAndHubNoticesDown() {
        val (sysId, token) = newSystem("window")
        val agent = BeszelAgent(config(token), FakeStatsProvider())
        val r = agent.runWindow(WindowOptions(maxDurationMs = 45_000, lingerAfterLastRequestMs = 2_000, minDataRequests = 1))
        println("window result: $r")
        assertEquals(WindowEnd.SERVED, r.end, r.toString())
        assertTrue(r.dataRequestsServed >= 1)
        assertTrue(r.durationMs < 20_000, "window should be short, was ${r.durationMs}")
        assertEquals(ConnectionState.DISCONNECTED, agent.status.state)
        // the data made it to the hub
        hub.await(10_000, "stats stored") { hub.latestStats(sysId).firstOrNull() }
        // after we disconnected the hub notices (marks down ~5 s later)
        hub.await(30_000, "hub marks system down after disconnect") { hub.system(sysId).takeIf { it.get("status").asString == "down" } }
    }

    @Test fun wrongHubKeyIsRejectedByAgentAndNothingIsServed() {
        val (sysId, token) = newSystem("wrongkey")
        val otherKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGlH2+Qx4oM0Cz4q5qk9m5eP6oXn3Hq8n4gP3dYkRw0x not-the-hub"
        val r = BeszelAgent(config(token, key = otherKey), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 20_000))
        println("wrong key result: $r")
        assertEquals(WindowEnd.AUTH_FAILED, r.end)
        assertEquals(0, r.dataRequestsServed)
        assertTrue(r.error!!.contains("signature"))
        assertTrue(hub.latestStats(sysId).isEmpty())
    }

    @Test fun wrongTokenIsRejectedWithAuthFailed() {
        val r = BeszelAgent(config(UUID.randomUUID().toString()), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 20_000))
        println("wrong token result: $r")
        assertEquals(WindowEnd.AUTH_FAILED, r.end)
        assertTrue(r.error!!.contains("401"))
    }

    @Test fun differentFingerprintForSameTokenIsRejectedByHub() {
        val (_, token) = newSystem("fpmismatch")
        val first = BeszelAgent(config(token, seed = "device-A"), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 30_000, lingerAfterLastRequestMs = 500))
        assertEquals(WindowEnd.SERVED, first.end, first.toString())
        // another install (different fingerprint, separate data dir) with the same token
        val other = Files.createTempDirectory("beszel-core-test2").toFile()
        try {
            val cfg = config(token, seed = "device-B").copy(dataDir = other)
            val second = BeszelAgent(cfg, FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 20_000))
            println("fingerprint mismatch result: $second")
            assertEquals(WindowEnd.AUTH_FAILED, second.end, second.toString())
            assertTrue(second.error!!.contains("fingerprint mismatch"), second.error)
        } finally { other.deleteRecursively() }
    }
}
