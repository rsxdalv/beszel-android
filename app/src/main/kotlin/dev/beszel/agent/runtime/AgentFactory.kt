package dev.beszel.agent.runtime

import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.settings.SettingsValidator
import dev.beszel.core.AgentConfig
import dev.beszel.core.AgentListener
import dev.beszel.core.BeszelAgent
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.PeerFilter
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
            hubHeaders = AgentConfig.parseHubHeaders(s.hubHeaders),
            dataDir = dataDir(),
            systemName = s.deviceName.trim().ifEmpty { null },
            fingerprintSeed = graph.settings.fingerprintSeed(),
            experimentalSshServer = if (s.mode == RunMode.ALWAYS_ON && s.sshEnabled) SshServerConfig(port = s.sshPort, peerFilter = peerFilter(s)) else null,
            logger = AndroidAgentLogger(redactor),
            allowCleartextToPublicHosts = s.allowCleartextPublicHub,
        )
    }

    /** Who may reach the SSH listener: everyone only if the user allowed it, otherwise local networks/VPNs and never mobile data. */
    fun peerFilter(s: AgentSettings): PeerFilter =
        if (s.sshAllowAnyNetwork) PeerFilter.ANY
        else AndroidPeerFilter(graph.app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)

    fun provider(s: AgentSettings): StatsProvider = NamedStatsProvider(graph.statsProvider(), s.deviceName.trim())

    fun create(s: AgentSettings, listener: AgentListener = AgentListener.NONE): BeszelAgent =
        BeszelAgent(config(s), provider(s), listener)
}
