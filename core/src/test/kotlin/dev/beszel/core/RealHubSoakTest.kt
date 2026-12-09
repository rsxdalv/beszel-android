package dev.beszel.core

import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.testutil.HubAdmin
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Soak: one ALWAYS_ON WebSocket session against a REAL hub for ~3.5 minutes, i.e. across the hub's first jittered
 * poll (30-57 s), its steady 60 s cadence and the 5 s `down` detector. Proves that our answers to the periodic polls
 * (and the side requests the hub issues) keep the system `up`, with no timeouts / SSH-fallback flapping.
 * Runs only when BESZEL_HUB_URL and BESZEL_SOAK=1 are set (slow).
 */
@Tag("hub")
class RealHubSoakTest {
    @Test fun alwaysOnSessionStaysUpAcrossSeveralHubPollCycles() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("BESZEL_SOAK") == "1", "BESZEL_SOAK=1 not set")
        val hub = HubAdmin()
        val token = UUID.randomUUID().toString()
        val sysId = hub.createSystem("core-soak-${token.take(6)}", wsToken = token)
        val dir = Files.createTempDirectory("beszel-soak").toFile()
        val agent = BeszelAgent(AgentConfig(hubUrl = System.getenv("BESZEL_HUB_URL")!!, token = token,
            hubPublicKeys = hub.publicKey(), dataDir = dir), FakeStatsProvider())
        agent.start()
        try {
            hub.await(30_000, "first up") { hub.system(sysId).takeIf { it.get("status").asString == "up" } }
            val t0 = System.currentTimeMillis()
            var samples = 0; var notUp = 0
            while (System.currentTimeMillis() - t0 < 210_000) {
                val st = hub.system(sysId).get("status").asString
                samples++; if (st != "up") { notUp++; println("[soak] status=$st at +${(System.currentTimeMillis() - t0) / 1000}s") }
                Thread.sleep(2_000)
            }
            val rows = hub.latestStats(sysId, 20).size
            val s = agent.status
            println("[soak] samples=$samples notUp=$notUp statsRows=$rows dataRequests=${s.dataRequestsServed} requests=${s.requestsServed} verifiedConnections=${s.verifiedConnections} attempts=${s.connectAttempts}")
            assertEquals(0, notUp, "system must stay up for the whole soak")
            assertEquals(1, s.verifiedConnections, "no reconnects expected")
            assertTrue(s.dataRequestsServed >= 3, "hub polled at least 3 times in 3.5 min, got ${s.dataRequestsServed}")
            assertTrue(rows >= 3, "stats rows stored: $rows")
        } finally { agent.stop(); hub.deleteSystem(sysId); dir.deleteRecursively() }
    }
}
