package dev.beszel.core

import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.testutil.HubAdmin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * EXPERIMENTAL SSH server against a REAL Beszel hub (v0.21.2): the hub dials the JVM listener with its own SSH client
 * (golang.org/x/crypto/ssh, curve25519-sha256 + chacha20-poly1305 only, user "u", hub key). Only runs when
 * BESZEL_HUB_URL is set; the hub must be able to reach this JVM at BESZEL_HUB_SSH_DIAL_HOST (default 127.0.0.1).
 */
@Tag("hub")
class RealHubSshTest {
    private lateinit var hub: HubAdmin
    private lateinit var hubKey: String
    private lateinit var dataDir: File
    private val created = ArrayList<String>()
    private val dialHost = System.getenv("BESZEL_HUB_SSH_DIAL_HOST") ?: "127.0.0.1"

    @BeforeEach fun setUp() {
        hub = HubAdmin(); hubKey = hub.publicKey()
        dataDir = Files.createTempDirectory("beszel-core-ssh-test").toFile()
    }

    @AfterEach fun tearDown() { created.forEach { hub.deleteSystem(it) }; dataDir.deleteRecursively() }

    private fun sshAgent(key: String = hubKey, onStatus: (AgentStatus) -> Unit = {}) = BeszelAgent(
        AgentConfig(
            hubUrl = null, token = "", hubPublicKeys = key, dataDir = dataDir,
            experimentalSshServer = SshServerConfig(port = 0, bindAddress = "0.0.0.0"),
            logger = AgentLogger { l, m, e -> if (l >= AgentLogger.Level.INFO) println("[agent] $l $m ${e ?: ""}") },
        ),
        FakeStatsProvider(), AgentListener(onStatus),
    )

    private fun addSystem(port: Int): String =
        hub.createSystem("core-ssh-test-$port", host = dialHost, port = port).also { created += it }

    @Test fun hubDialsTheAgentAndShowsItUpWithSaneStats() {
        val agent = sshAgent()
        agent.start()
        try {
            val port = hub.await(5_000, "ssh listening") { agent.status.ssh?.takeIf { it.listening }?.port }
            val sysId = addSystem(port)
            val up = hub.await(40_000, "hub status up over SSH") { hub.system(sysId).takeIf { it.get("status").asString == "up" } }
            val info = up.getAsJsonObject("info")
            assertEquals("0.21.2", info.get("v").asString)
            assertEquals(1, info.get("ct").asInt, "ConnectionType must be SSH(1)")
            assertEquals(8, info.get("t").asInt)
            assertEquals(12.35, info.get("cpu").asDouble, 0.001)
            val stats = hub.await(15_000, "stats record") { hub.latestStats(sysId).firstOrNull() }.getAsJsonObject("stats")
            assertEquals(3.0, stats.get("mu").asDouble, 0.001)
            assertEquals(41.23, stats.getAsJsonObject("t").get("cpu-thermal").asDouble, 0.001)
            val details = hub.await(10_000, "details") { hub.details(sysId) }
            assertEquals("Pixel-Test", details.get("hostname").asString)
            val st = agent.status
            assertTrue(st.dataRequestsServed >= 1, st.toString())
            assertNotNull(st.lastDataServedAtMs)
            assertEquals(true, st.ssh?.listening)
            assertTrue((st.ssh?.activeConnections ?: 0) >= 1, "the hub keeps its SSH connection open: ${st.ssh}")
            // a second poll over the same connection (the hub reuses it, new session per request)
            val before = st.dataRequestsServed
            hub.await(130_000, "second GetData over the same SSH connection") { if (agent.status.dataRequestsServed > before) true else null }
        } finally { agent.stop() }
        assertEquals(false, agent.status.running)
    }

    @Test fun hubKeyNotInAuthorizedListIsRefused() {
        val other = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGlH2+Qx4oM0Cz4q5qk9m5eP6oXn3Hq8n4gP3dYkRw0x not-the-hub"
        val agent = sshAgent(key = other)
        agent.start()
        try {
            val port = hub.await(5_000, "ssh listening") { agent.status.ssh?.takeIf { it.listening }?.port }
            val sysId = addSystem(port)
            Thread.sleep(8_000)
            assertEquals(0, agent.status.dataRequestsServed)
            assertTrue(hub.system(sysId).get("status").asString != "up")
            assertTrue(hub.latestStats(sysId).isEmpty())
        } finally { agent.stop() }
    }
}
