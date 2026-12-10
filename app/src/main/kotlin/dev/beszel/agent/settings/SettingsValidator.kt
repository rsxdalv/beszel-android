package dev.beszel.agent.settings

import dev.beszel.core.AgentConfig
import dev.beszel.core.crypto.HubKeyException
import dev.beszel.core.crypto.HubPublicKey

/** Which form field an error belongs to. */
enum class Field { HUB_URL, TOKEN, HUB_KEY, HUB_HEADERS, DEVICE_NAME, INTERVAL, MAX_WINDOW, LINGER, SSH_PORT }

data class ValidationResult(val errors: Map<Field, String>) {
    val ok: Boolean get() = errors.isEmpty()

    /** One line per error, for logs/toasts. Contains no secret (messages never echo the token or header values). */
    fun summary(): String = errors.entries.joinToString("; ") { "${it.key}: ${it.value}" }
}

object SettingsValidator {
    private val DEVICE_NAME = Regex("^[A-Za-z0-9._-]{1,63}$")
    private val SCHEMES = setOf("http", "https", "ws", "wss")

    /**
     * Validates what is needed to run in [AgentSettings.mode]. Error messages never contain the token or header values.
     * Returns a map field -> message (empty = valid).
     */
    fun validate(s: AgentSettings): ValidationResult {
        val e = LinkedHashMap<Field, String>()

        val url = s.hubUrl.trim()
        if (url.isEmpty()) {
            e[Field.HUB_URL] = "Enter the hub URL, e.g. https://beszel.example.com"
        } else {
            val scheme = url.substringBefore("://", "").lowercase()
            if (!url.contains("://") || scheme !in SCHEMES) {
                e[Field.HUB_URL] = "The URL must start with http://, https://, ws:// or wss://"
            } else try {
                AgentConfig.buildWebSocketUrl(url)
                if (!s.allowCleartextPublicHub && AgentConfig.isCleartextToPublicAddress(url)) {
                    e[Field.HUB_URL] = "An http:// hub on a public address would get the token unencrypted. Use https://, or allow it below"
                }
            } catch (ex: IllegalArgumentException) {
                e[Field.HUB_URL] = "Not a valid URL: ${ex.message?.removePrefix("invalid hubUrl: ") ?: "unparsable"}"
            }
        }

        val token = s.token.trim()
        when {
            token.isEmpty() -> e[Field.TOKEN] = "Enter the token from the hub's \"Add system\" dialog"
            token.length > 64 -> e[Field.TOKEN] = "A token is at most 64 characters (the hub rejects longer ones)"
            token.any { it.isWhitespace() || it.isISOControl() } -> e[Field.TOKEN] = "A token contains no spaces or control characters"
        }

        if (s.hubPublicKey.isBlank()) {
            e[Field.HUB_KEY] = "Paste the hub's public key (ssh-ed25519 AAAA...) from the \"Add system\" dialog"
        } else try {
            HubPublicKey.parseAuthorizedKeys(s.hubPublicKey)
        } catch (ex: HubKeyException) {
            e[Field.HUB_KEY] = "Not a usable hub key (${ex.message}). Expected one line like: ssh-ed25519 AAAAC3Nza..."
        }

        if (s.hubHeaders.isNotBlank()) try {
            AgentConfig.parseHubHeaders(s.hubHeaders)
        } catch (ex: IllegalArgumentException) {
            e[Field.HUB_HEADERS] = (ex.message ?: "Invalid headers") + " (use \"Name: value\", one per line)"
        }

        if (s.deviceName.isNotEmpty() && !DEVICE_NAME.matches(s.deviceName)) {
            e[Field.DEVICE_NAME] = "Use 1-63 letters, digits, '.', '_' or '-'"
        }

        when (s.mode) {
            RunMode.SLEEPY -> {
                if (s.sleepyIntervalMin !in AgentSettings.MIN_INTERVAL_MIN..AgentSettings.MAX_INTERVAL_MIN) {
                    e[Field.INTERVAL] = "Interval must be ${AgentSettings.MIN_INTERVAL_MIN}..${AgentSettings.MAX_INTERVAL_MIN} minutes"
                }
                if (s.sleepyMaxWindowSec !in 10..300) e[Field.MAX_WINDOW] = "Maximum window must be 10..300 seconds"
                if (s.sleepyLingerSec !in 0..30) e[Field.LINGER] = "Linger must be 0..30 seconds"
            }
            RunMode.ALWAYS_ON -> {
                if (s.sshEnabled && s.sshPort !in 1024..65535) e[Field.SSH_PORT] = "Port must be 1024..65535 (an app cannot bind lower ports)"
            }
        }
        return ValidationResult(e)
    }
}
