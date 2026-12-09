package dev.beszel.core.ssh

import dev.beszel.core.AgentConfig
import dev.beszel.core.SshServerConfig
import dev.beszel.core.SshStatus
import dev.beszel.core.proto.AgentCore

/** STUB, replaced below. */
internal class SshAgentServer(
    private val config: AgentConfig,
    private val cfg: SshServerConfig,
    private val core: AgentCore,
    private val host: Host,
) {
    interface Host {
        fun onStatus(s: SshStatus)
        fun onRequestServed(action: Int)
    }
    fun start() {}
    fun stop() {}
}
