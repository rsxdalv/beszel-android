package dev.beszel.agent

import android.content.Context
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.google.gson.JsonObject
import dev.beszel.agent.service.AgentService
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.sleepy.WindowWorker
import dev.beszel.agent.testutil.HubAdmin
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.initTestWorkManager
import dev.beszel.core.ConnectionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * END-TO-END against a REAL Beszel hub (v0.21.2), no fake in between: the app's real [AgentService] (ALWAYS_ON) and the
 * real [WindowWorker] (SLEEPY) run under Robolectric and talk to the hub over a real socket.
 * Skipped unless BESZEL_HUB_URL is set (admin creds: BESZEL_HUB_ADMIN_EMAIL / _PASSWORD, harness defaults otherwise):
 *
 *   HUB_PORT=18091 ... beszel-hub serve --http 127.0.0.1:18091 --dir <dir>
 *   BESZEL_HUB_URL=http://127.0.0.1:18091 ./gradlew :app:testDebugUnitTest --tests '*RealHubE2ETest'
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RealHubE2ETest {
    private lateinit var hub: HubAdmin
    private lateinit var hubKey: String
    private val created = ArrayList<String>()

    @Before fun setUp() {
        assumeTrue("BESZEL_HUB_URL not set: real-hub end-to-end tests skipped", !System.getenv("BESZEL_HUB_URL").isNullOrBlank())
        hub = HubAdmin()
        hubKey = hub.publicKey()
        initTestWorkManager()
    }

    @After fun tearDown() {
        if (::hub.isInitialized) created.forEach { hub.deleteSystem(it) }
    }

    private fun newSystem(label: String): Pair<String, String> {
        val token = UUID.randomUUID().toString()
        val id = hub.createSystem("app-e2e-$label-${token.take(6)}", wsToken = token)
        created += id
        return id to token
    }

    private fun settings(token: String, mode: RunMode, name: String, f: AgentSettings.() -> AgentSettings = { this }) = AgentSettings(
        hubUrl = System.getenv("BESZEL_HUB_URL")!!, token = token, hubPublicKey = hubKey, mode = mode, enabled = true, deviceName = name,
        sleepyMaxWindowSec = 60, sleepyLingerSec = 6,
    ).f()

    private fun <T : Any> waitFor(what: String, timeoutMs: Long, pollMs: Long = 200, cond: () -> T?): T {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var last: Throwable? = null
        while (System.nanoTime() < end) {
            try { cond()?.let { return it } } catch (e: Exception) { last = e }
            Thread.sleep(pollMs)
        }
        throw AssertionError("timed out after $timeoutMs ms waiting for $what" + (last?.let { " (last error: $it)" } ?: ""))
    }

    private fun status(id: String) = hub.system(id).get("status").asString

    // ----------------------------------------------------------------------------------------------- ALWAYS_ON

    @Test fun alwaysOnServiceRegistersWithTheRealHubAndStatsAreStored() {
        val (sysId, token) = newSystem("always")
        graph.statsProviderOverride = null // the REAL AndroidStatsProvider (Robolectric's emulated Android 14)
        graph.settings.save(settings(token, RunMode.ALWAYS_ON, "e2e-android-phone"))

        val c = Robolectric.buildService(AgentService::class.java, AgentService.startIntent(app())).create()
        try {
            c.get().onStartCommand(AgentService.startIntent(app()), 0, 1)
            waitFor("agent CONNECTED", 20_000) { graph.bus.state.agent?.takeIf { it.state == ConnectionState.CONNECTED } }
            val up = waitFor("hub status up", 30_000) { hub.system(sysId).takeIf { it.get("status").asString == "up" } }
            val info = up.getAsJsonObject("info")
            println("E2E always-on: system status=${up.get("status").asString} info=$info")
            assertEquals("0.21.2", info.get("v").asString)
            assertEquals("WebSocket connection type", 2, info.get("ct").asInt)

            val details = waitFor("system details", 15_000) { hub.details(sysId) }
            println("E2E always-on: system_details=$details")
            assertEquals("hostname comes from the settings override", "e2e-android-phone", details.get("hostname").asString)
            assertTrue("Android-flavoured OS details: $details", details.toString().contains("Android"))

            val stats = waitFor("a stored stats record", 15_000) { hub.latestStats(sysId).firstOrNull() }.getAsJsonObject("stats")
            println("E2E always-on: latest stats=$stats")
            assertTrue("memory total > 0", stats.get("m").asDouble > 0.0)
            assertNotNull(stats.get("d"))
            assertTrue(graph.bus.state.agent!!.dataRequestsServed >= 1)
            // diagnostics are available from the real provider after the first sample
            assertNotNull(graph.liveDiagnostics())

            // user presses Stop in the notification: the hub notices and flips the system to down
            c.get().onStartCommand(AgentService.stopIntent(app()), 0, 2)
            waitFor("hub status down after Stop", 40_000, 500) { status(sysId).takeIf { it == "down" } }
            println("E2E always-on: after Stop the hub shows status=${status(sysId)}")
        } finally {
            c.destroy()
        }
    }

    // -------------------------------------------------------------------------------------------------- SLEEPY

    private fun runWorker(kind: String): ListenableWorker.Result =
        TestListenableWorkerBuilder<WindowWorker>(app())
            .setInputData(Data.Builder().putString(WindowWorker.KEY_KIND, kind).build()).build().startWork().get()

    @Test fun sleepyWorkerServesWindowsHubIsUpDuringAndDownAfterAndRatesSurviveBetweenWindows() {
        val (sysId, token) = newSystem("sleepy")
        graph.statsProviderOverride = TestStatsProvider() // counters grow per sample => visible rates from window 2 on
        graph.settings.save(settings(token, RunMode.SLEEPY, "e2e-sleepy-phone"))

        // window 1, run on a thread so the test can watch the hub WHILE it is open
        val sawUp = AtomicReference<String?>(null)
        val result = AtomicReference<ListenableWorker.Result?>(null)
        val t = Thread { result.set(runWorker(WindowWorker.KIND_WAKE_NOW)) }
        t.start()
        val upSeen = try {
            waitFor("hub up during the window", 30_000, 100) { status(sysId).takeIf { it == "up" } }
        } finally { sawUp.set("checked") }
        t.join(60_000)
        assertEquals(ListenableWorker.Result.success(), result.get())
        val w1 = graph.runState.lastWindow()!!
        println("E2E sleepy window 1: hub status during window=$upSeen, result=$w1")
        assertEquals("up", upSeen)
        assertEquals("SERVED", w1.end)
        assertTrue(w1.dataRequests >= 1)

        waitFor("hub down after the window", 40_000, 500) { status(sysId).takeIf { it == "down" } }
        println("E2E sleepy: after the window the hub shows status=${status(sysId)}")

        val first = waitFor("stats of window 1", 10_000) { hub.latestStats(sysId, 5).takeIf { it.isNotEmpty() } }
        assertEquals(1, first.size)
        val s1 = first[0].getAsJsonObject("stats")
        println("E2E sleepy window 1 stats: $s1")
        val details = hub.details(sysId)!!
        assertEquals("e2e-sleepy-phone", details.get("hostname").asString)

        // window 2: rates need the baseline persisted by window 1 (counters exist only in the phone's process memory otherwise)
        assertNotNull(graph.runState.baseline(System.currentTimeMillis(), 3_600_000))
        // core only borrows a persisted baseline that spans >= half the hub's 60 s cache interval (same guard as the Go agent)
        waitFor("30 s since the first window", 40_000, 500) { (System.currentTimeMillis() - w1.atMs >= 32_000).takeIf { it } }
        assertEquals(ListenableWorker.Result.success(), runWorker(WindowWorker.KIND_WAKE_NOW))
        val w2 = graph.runState.lastWindow()!!
        println("E2E sleepy window 2: $w2")
        assertEquals("SERVED", w2.end)
        val both = waitFor("stats of window 2", 10_000) { hub.latestStats(sysId, 5).takeIf { it.size >= 2 } }
        val s2 = both[0].getAsJsonObject("stats") // newest first
        println("E2E sleepy window 2 stats: $s2")
        val b = s2.getAsJsonArray("b")
        assertNotNull("bandwidth present in window 2 (needs the seeded baseline)", b)
        assertTrue("non-zero bandwidth in window 2: $b", b[0].asLong > 0 || b[1].asLong > 0)
        assertEquals(2, graph.runState.windowCount())
        waitFor("hub down after window 2", 40_000, 500) { status(sysId).takeIf { it == "down" } }
    }
}
