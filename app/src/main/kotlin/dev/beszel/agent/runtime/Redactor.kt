package dev.beszel.agent.runtime

import android.util.Log
import dev.beszel.core.AgentConfig
import dev.beszel.core.AgentLogger

/** Removes secrets (token, header values) from text before it reaches logcat or the UI. */
class Redactor(secrets: Collection<String>) {
    private val secrets = secrets.map { it.trim() }.filter { it.length >= 4 }.sortedByDescending { it.length }

    fun redact(text: String?): String? {
        if (text == null) return null
        var out: String = text
        for (s in secrets) out = out.replace(s, "***")
        return out
    }

    companion object {
        /** The secrets inside user settings: the token and every header VALUE. */
        fun forSettings(token: String, hubHeaders: String): Redactor {
            val values = try {
                AgentConfig.parseHubHeaders(hubHeaders).map { it.second }
            } catch (_: Exception) {
                emptyList()
            }
            return Redactor(listOf(token) + values)
        }
    }
}

/**
 * [AgentLogger] -> logcat. The core library never logs the token, but this logger redacts it anyway
 * (defence in depth) and prints exceptions as "Class: message" without stack traces below ERROR.
 */
class AndroidAgentLogger(private val redactor: Redactor, private val tag: String = "BeszelAgent") : AgentLogger {
    override fun log(level: AgentLogger.Level, message: String, error: Throwable?) {
        val msg = redactor.redact(message) ?: ""
        val full = if (error == null) msg else "$msg: ${error.javaClass.simpleName}: ${redactor.redact(error.message)}"
        when (level) {
            AgentLogger.Level.DEBUG -> Log.d(tag, full)
            AgentLogger.Level.INFO -> Log.i(tag, full)
            AgentLogger.Level.WARN -> Log.w(tag, full)
            AgentLogger.Level.ERROR -> {
                Log.e(tag, full)
                if (error != null) Log.e(tag, redactor.redact(Log.getStackTraceString(error)) ?: "")
            }
        }
    }
}
