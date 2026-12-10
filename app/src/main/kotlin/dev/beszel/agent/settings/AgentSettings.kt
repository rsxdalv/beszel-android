package dev.beszel.agent.settings

/** How the app talks to the hub. See docs/APP.md for the exact semantics of each mode. */
enum class RunMode { ALWAYS_ON, SLEEPY }

/**
 * Everything the user configures. Plain data, no Android types, so validation is unit-testable.
 *
 * [token] and [hubHeaders] are SECRETS: never log them, never put them in notifications or diagnostics
 * (see [dev.beszel.agent.runtime.Redactor]).
 */
data class AgentSettings(
    val hubUrl: String = "",
    /**
     * Allow an unencrypted (`http://`) hub outside local networks/VPNs. Off by default: the token and the hub's replayable
     * signature would cross the internet in clear text (see AgentConfig.allowCleartextToPublicHosts).
     */
    val allowCleartextPublicHub: Boolean = false,
    val token: String = "",
    /** The hub's public key (`ssh-ed25519 AAAA...`) from the hub's "Add system" dialog. */
    val hubPublicKey: String = "",
    val mode: RunMode = RunMode.ALWAYS_ON,
    /** User intent: ALWAYS_ON = the service should be running, SLEEPY = windows should be scheduled. */
    val enabled: Boolean = false,

    // SLEEPY
    val sleepyIntervalMin: Int = DEFAULT_INTERVAL_MIN,
    val sleepyMaxWindowSec: Int = DEFAULT_MAX_WINDOW_SEC,
    val sleepyLingerSec: Int = DEFAULT_LINGER_SEC,

    // ALWAYS_ON
    val keepCpuAwake: Boolean = false,
    val sshEnabled: Boolean = false,
    val sshPort: Int = DEFAULT_SSH_PORT,
    /**
     * Let the SSH listener answer peers outside local networks and VPNs, including over mobile data. Off by default:
     * the listener binds every interface, and on mobile data it can be reachable from the internet (see AndroidPeerFilter).
     */
    val sshAllowAnyNetwork: Boolean = false,

    // both
    val startOnBoot: Boolean = false,
    /** HUB_HEADERS syntax: `Name: value` pairs separated by commas or new lines (secret values, e.g. Cloudflare Access). */
    val hubHeaders: String = "",
    /** Optional override of the device name the hub shows ("" = use the name Android reports). */
    val deviceName: String = "",
) {
    /** Intervals below WorkManager's 15 minute minimum are driven by chained one-time work (inexact). */
    val isSleepyChained: Boolean get() = sleepyIntervalMin < WORKMANAGER_MIN_PERIODIC_MIN

    companion object {
        const val DEFAULT_INTERVAL_MIN = 15
        const val DEFAULT_MAX_WINDOW_SEC = 90
        const val DEFAULT_LINGER_SEC = 3
        const val DEFAULT_SSH_PORT = 45876

        /** WorkManager's hard minimum for periodic work. Shorter intervals use chained one-time work (inexact). */
        const val WORKMANAGER_MIN_PERIODIC_MIN = 15

        /** What the UI offers. 5 and 10 are "chained" (see docs/APP.md), the rest are real periodic work. */
        val INTERVAL_CHOICES_MIN = listOf(5, 10, 15, 30, 60, 120, 360)
        const val MIN_INTERVAL_MIN = 5
        const val MAX_INTERVAL_MIN = 24 * 60
    }
}
