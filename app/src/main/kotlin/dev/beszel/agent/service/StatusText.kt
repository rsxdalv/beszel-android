package dev.beszel.agent.service

import dev.beszel.core.AgentStatus
import dev.beszel.core.ConnectionState

/** Human text for a core [AgentStatus]. Never includes the token (core's messages are token-free; see Redactor). */
object StatusText {
    fun state(s: AgentStatus?): String = when {
        s == null || !s.running -> "Stopped"
        s.state == ConnectionState.CONNECTED -> "Connected to hub"
        s.state == ConnectionState.VERIFYING -> "Connecting to hub (verifying)"
        s.state == ConnectionState.CONNECTING -> "Connecting to hub"
        s.nextAttemptInMs > 0 -> "Disconnected, retrying in ${(s.nextAttemptInMs + 999) / 1000} s"
        else -> "Disconnected"
    }

    /** Notification body: state plus the time of the last request served. [fmt] formats a wall-clock time. */
    fun notification(s: AgentStatus?, fmt: (Long) -> String): String {
        val last = s?.lastDataServedAtMs?.let { "last data served ${fmt(it)}" } ?: "no data served yet"
        return "${state(s)} · $last"
    }

    fun shortError(s: AgentStatus?, max: Int = 120): String? =
        s?.lastError?.lineSequence()?.firstOrNull()?.let { if (it.length > max) it.take(max - 1) + "…" else it }
}
