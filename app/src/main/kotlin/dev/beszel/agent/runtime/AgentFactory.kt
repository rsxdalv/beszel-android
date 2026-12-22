package dev.beszel.agent.runtime

import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.settings.SettingsValidator
import dev.beszel.core.AgentConfig
import dev.beszel.core.AgentListener
import dev.beszel.core.BeszelAgent
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.SshServerConfig
import dev.beszel.core.StatsProvider
import java.io.File

/** Thrown when settings cannot produce a usable [AgentConfig]; the message never contains secrets. */
class ConfigException(message: String) : Exception(message)

/** Wraps a provider and replaces the reported host name with the user's override (the hub shows DeviceInfo.hostname). */
class NamedStatsProvider(private val delegate: StatsProvider, private val nameOverride: String) : StatsProvider {
    override fun deviceInfo(): DeviceInfo {
        val i = delegate.deviceInfo()
        return if (nameOverride.isBlank()) i else i.copy(hostname = nameOverride)
    }

    override fun sample(): DeviceSnapshot = delegate.sample()
}

/** Builds core objects from [AgentSettings]. The only place where settings meet [AgentConfig]. */
class AgentFactory(private val graph: AppGraph) {

    private companion object {
        const val CHECKIN_HEADER = "X-Beszel-Checkin"
    }

    /** `filesDir/beszel`: keeps the fingerprint (and the experimental SSH host key). Survives app updates. */
    fun dataDir(): File = File(graph.app.filesDir, "beszel").also { it.mkdirs() }

    fun config(s: AgentSettings): AgentConfig {
        val v = SettingsValidator.validate(s)
        if (!v.ok) throw ConfigException("Invalid settings: ${v.summary()}")
        val redactor = Redactor.forSettings(s.token.trim(), s.hubHeaders)
        return AgentConfig(
            hubUrl = s.hubUrl.trim(),
            token = s.token.trim(),
            hubPublicKeys = s.hubPublicKey.trim(),
            hubHeaders = hubHeaders(s),
            dataDir = dataDir(),
            systemName = s.deviceName.trim().ifEmpty { null },
            fingerprintSeed = graph.settings.fingerprintSeed(),
            experimentalSshServer = if (s.mode == RunMode.ALWAYS_ON && s.sshEnabled) SshServerConfig(port = s.sshPort) else null,
            logger = AndroidAgentLogger(redactor),
        )
    }

    /**
     * The user's extra headers, plus (SLEEPY only) how often this phone checks in. A "Beszel Droid" hub uses that to
     * show the phone as sleeping instead of down between windows; a stock Beszel hub ignores unknown headers.
     */
    private fun hubHeaders(s: AgentSettings): List<Pair<String, String>> {
        val own = AgentConfig.parseHubHeaders(s.hubHeaders)
        if (s.mode != RunMode.SLEEPY || own.any { it.first.equals(CHECKIN_HEADER, ignoreCase = true) }) return own
        return own + (CHECKIN_HEADER to (s.sleepyIntervalMin * 60).toString())
    }

    fun provider(s: AgentSettings): StatsProvider = NamedStatsProvider(graph.statsProvider(), s.deviceName.trim())

    fun create(s: AgentSettings, listener: AgentListener = AgentListener.NONE): BeszelAgent =
        BeszelAgent(config(s), provider(s), listener)
}
