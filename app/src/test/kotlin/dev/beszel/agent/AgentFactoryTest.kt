package dev.beszel.agent

import dev.beszel.agent.runtime.ConfigException
import dev.beszel.agent.service.AgentService
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.sleepy.WindowRunner
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.await
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.hubSettings
import dev.beszel.agent.testutil.initTestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentFactoryTest {
    private lateinit var hub: FakeHub

    @Before fun setUp() {
        hub = FakeHub()
        initTestWorkManager()
        graph.statsProviderOverride = TestStatsProvider()
    }

    @After fun tearDown() { hub.close() }

    @Test fun configMapsSettingsToCore() {
        val s = hubSettings(hub, RunMode.ALWAYS_ON) { copy(hubHeaders = "X-Test: abc\nCF-Access: xyz", deviceName = "phone-1", sshEnabled = true, sshPort = 45999) }
        val cfg = graph.agentFactory.config(s)
        assertEquals(hub.url, cfg.hubUrl)
        assertEquals(hub.token, cfg.token)
        assertEquals(listOf("X-Test" to "abc", "CF-Access" to "xyz"), cfg.hubHeaders)
        assertEquals("phone-1", cfg.systemName)
        assertEquals(45999, cfg.experimentalSshServer!!.port)
        assertEquals("dataDir lives in filesDir (survives updates)", File(app().filesDir, "beszel"), cfg.dataDir)
        assertTrue(cfg.dataDir!!.isDirectory)
        assertEquals("seed is the stored per-install value", graph.settings.fingerprintSeed(), cfg.fingerprintSeed)
    }

    @Test fun sshPeerFilterIsLocalNetworksWithoutMobileDataUnlessTheUserAllowsAnyNetwork() {
        val s = hubSettings(hub, RunMode.ALWAYS_ON) { copy(sshEnabled = true) }
        assertTrue(graph.agentFactory.config(s).experimentalSshServer!!.peerFilter is dev.beszel.agent.runtime.AndroidPeerFilter)
        assertEquals(dev.beszel.core.PeerFilter.ANY, graph.agentFactory.config(s.copy(sshAllowAnyNetwork = true)).experimentalSshServer!!.peerFilter)
    }

    @Test fun cleartextOverrideIsPassedToCore() {
        val s = hubSettings(hub, RunMode.ALWAYS_ON)
        assertTrue("FakeHub is http on loopback: restricted to local networks", graph.agentFactory.config(s).restrictCleartextToLocalNetworks)
        assertTrue(graph.agentFactory.config(s.copy(allowCleartextPublicHub = true)).allowCleartextToPublicHosts)
    }

    @Test fun sshIsAlwaysOnOnly() {
        val s = hubSettings(hub, RunMode.SLEEPY) { copy(sshEnabled = true) }
        assertNull(graph.agentFactory.config(s).experimentalSshServer)
    }

    @Test fun invalidSettingsThrowConfigExceptionWithoutSecrets() {
        val s = hubSettings(hub) { copy(token = "x".repeat(100)) }
        try {
            graph.agentFactory.config(s)
            error("expected ConfigException")
        } catch (e: ConfigException) {
            assertTrue(!e.message!!.contains("xxxx"))
        }
    }

    @Test fun fingerprintIsStableAcrossWindowsAndPersistedInFilesDir() {
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = true) { copy(sleepyLingerSec = 0) })
        assertEquals("SERVED", WindowRunner(graph).run("PERIODIC")!!.end)
        val f = File(app().filesDir, "beszel/fingerprint")
        assertTrue(f.isFile)
        val first = f.readText()
        assertEquals("SERVED", WindowRunner(graph).run("PERIODIC")!!.end)
        assertEquals(first, f.readText())
    }

    @Test fun extraHeadersAreSentToTheHub() {
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = true) { copy(hubHeaders = "X-Edge-Auth: s3cret", sleepyLingerSec = 0) })
        WindowRunner(graph).run("PERIODIC")
        assertEquals("s3cret", hub.upgradeRequests.first().getHeader("X-Edge-Auth"))
        assertEquals(hub.token, hub.upgradeRequests.first().getHeader("X-Token"))
    }

    @Test fun experimentalSshListenerLivesAndDiesWithTheService() {
        val port = ServerSocket(0).use { it.localPort }
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true) { copy(sshEnabled = true, sshPort = port) })
        val c = Robolectric.buildService(AgentService::class.java, AgentService.startIntent(app())).create()
        c.get().onStartCommand(AgentService.startIntent(app()), 0, 1)
        try {
            await("ssh listening") { graph.bus.state.agent?.ssh?.listening == true }
            assertEquals(port, graph.bus.state.agent!!.ssh!!.port)
            java.net.Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 5000
                val banner = s.getInputStream().bufferedReader().readLine()
                assertTrue(banner, banner.startsWith("SSH-2.0-beszel_"))
            }
        } finally {
            c.destroy()
        }
        await("port released after the service ended") { runCatching { ServerSocket(port).close() }.isSuccess }
        assertNotNull(port)
    }
}
