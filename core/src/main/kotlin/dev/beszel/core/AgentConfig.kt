package dev.beszel.core

import dev.beszel.core.crypto.HubPublicKey
import java.io.File
import java.io.ByteArrayInputStream
import java.net.URI
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory

/** Optional diagnostics sink (no android.util.Log in :core). Called from internal threads; must not block. */
fun interface AgentLogger {
    fun log(level: Level, message: String, error: Throwable?)

    enum class Level { DEBUG, INFO, WARN, ERROR }

    companion object {
        val NONE = AgentLogger { _, _, _ -> }
    }
}

/**
 * Reconnect policy for ALWAYS_ON: delay before attempt n (n = 0, 1, ...) is
 * `min(max, initial * multiplier^n)`, then randomised to `[delay * (1 - jitter), delay]` ("equal jitter" family),
 * so a hub restart does not make every agent come back in the same second.
 */
data class BackoffPolicy(
    val initialMs: Long = 1_000,
    val maxMs: Long = 60_000,
    val multiplier: Double = 2.0,
    val jitter: Double = 0.5,
    /** Minimum delay used after an authentication failure (wrong token / key): retrying fast cannot fix it. */
    val authFailureMinMs: Long = 30_000,
) {
    init {
        require(initialMs > 0 && maxMs >= initialMs && multiplier >= 1.0 && jitter in 0.0..1.0)
    }

    fun delayMs(attempt: Int, random: java.util.Random, authFailure: Boolean = false): Long {
        var d = initialMs.toDouble()
        repeat(attempt.coerceAtMost(40)) { d = (d * multiplier).coerceAtMost(maxMs.toDouble()) }
        var capped = d.coerceAtMost(maxMs.toDouble()).toLong()
        if (authFailure) capped = capped.coerceAtLeast(authFailureMinMs)
        val low = capped * (1.0 - jitter)
        return (low + random.nextDouble() * (capped - low)).toLong().coerceAtLeast(1)
    }
}

/**
 * EXPERIMENTAL: hub -> agent SSH server (the hub dials this device, like for a normal Beszel agent on :45876).
 * Only the hub's ed25519 key (from [AgentConfig.hubPublicKeys]) is authorised, and by default only peers on a local
 * network or VPN may connect at all ([peerFilter]). Verified against a real hub on a JVM;
 * NOT verified on a real Android device (see docs/CORE_API.md). Needs the phone to be reachable from the hub.
 * The host key is persisted in `dataDir/ssh_host_key` when [AgentConfig.dataDir] is set, otherwise generated per start.
 */
data class SshServerConfig(
    /** TCP port; 0 picks a free one (see [SshStatus.port] for the bound port). */
    val port: Int = 45876,
    /** Interface to bind; "0.0.0.0" = all. */
    val bindAddress: String = "0.0.0.0",
    /** Connections without traffic for this long are closed (the Go agent uses 70 s). */
    val idleTimeoutMs: Long = 70_000,
    /** Authenticated (hub) connections at once; a further one is disconnected after authenticating. A hub keeps a single one. */
    val maxConnections: Int = 4,
    /**
     * Peers still in the handshake/authentication at once. Independent of [maxConnections]. When the budget is full, a
     * newcomer takes the slot of the oldest pending peer of the address that holds the most slots, if that address holds
     * more than the newcomer's; otherwise the newcomer is closed at once. So idle connections cannot lock the hub out.
     */
    val maxUnauthenticated: Int = 8,
    /** Pending (unauthenticated) connections one address may hold; an IPv6 /64 counts as one address. */
    val maxUnauthenticatedPerAddress: Int = 2,
    /** Absolute time from accept to successful authentication (not per read), so slow-drip peers cannot hold a slot. */
    val loginTimeoutMs: Long = 30_000,
    /** Which peers may connect at all, checked before any SSH traffic. Default: local networks and VPNs only. */
    val peerFilter: PeerFilter = PeerFilter.LOCAL_NETWORKS,
) {
    init {
        require(maxConnections >= 1 && maxUnauthenticated >= 1 && maxUnauthenticatedPerAddress >= 1) { "SSH connection limits must be >= 1" }
    }
}

/**
 * Everything the agent needs. Mirrors the real agent's environment variables:
 * HUB_URL, TOKEN, KEY, HUB_HEADERS, SYSTEM_NAME, data dir (fingerprint), plus SSH (LISTEN) and timing knobs.
 */
data class AgentConfig(
    /** `http(s)://hub:8090` (or ws/wss). Null = SSH-only mode (needs [experimentalSshServer]). */
    val hubUrl: String? = null,
    /** Registration token shown in the hub's "Add system" dialog (<= 64 chars). */
    val token: String = "",
    /** Hub public key(s) in authorized_keys format (the hub's "KEY"). One `ssh-ed25519 AAAA...` per line. */
    val hubPublicKeys: String,
    /** Reported as Info.AgentVersion and `X-Beszel`; must be semver >= 0.13.0 (the hub gates wire formats on it). */
    val agentVersion: String = DEFAULT_AGENT_VERSION,
    /** Extra WebSocket handshake headers (HUB_HEADERS), e.g. Cloudflare Access. `X-Token` / `X-Beszel` are ignored. */
    val hubHeaders: List<Pair<String, String>> = emptyList(),
    /** Directory to persist the fingerprint in (file `fingerprint`). Strongly recommended. */
    val dataDir: File? = null,
    /** Optional name suggested to the hub when a universal token creates the system (SYSTEM_NAME). */
    val systemName: String? = null,
    /** Stable per-install input for the fingerprint (e.g. derived from ANDROID_ID); default: hostname+cpu+model. */
    val fingerprintSeed: String? = null,
    /** Extra trusted CA certificates (PEM, CA_CERT_FILE equivalent) for a private https hub; null = system roots. */
    val caCertificatesPem: String? = null,
    val userAgent: String = DEFAULT_USER_AGENT,
    val connectTimeoutMs: Long = 15_000,
    /** WebSocket ping interval (keeps NAT mappings alive, detects dead links within ~2x this). */
    val pingIntervalMs: Long = 30_000,
    /** Max time between WebSocket open and the hub's CheckFingerprint challenge before giving up. */
    val verifyTimeoutMs: Long = 20_000,
    val backoff: BackoffPolicy = BackoffPolicy(),
    val experimentalSshServer: SshServerConfig? = null,
    val logger: AgentLogger = AgentLogger.NONE,
    /**
     * Over `http://` / `ws://` the token, the hub's (replayable) signature and all data cross the network in clear text.
     * By default such a hub may only be on a local network or VPN: an IP-literal URL must be a local address (checked
     * here) and a host name must resolve to one (checked when connecting; only its local addresses are used and no HTTP
     * proxy is involved). `true` lifts the restriction, for a hub that is only reachable unencrypted over the internet.
     */
    val allowCleartextToPublicHosts: Boolean = false,
) {
    /** Parsed hub keys; throws [dev.beszel.core.crypto.HubKeyException] at construction if unusable. */
    val parsedHubKeys: List<HubPublicKey> = HubPublicKey.parseAuthorizedKeys(hubPublicKeys)

    /** `ws(s)://host/<base path>/api/beszel/agent-connect`, null if [hubUrl] is null. */
    val webSocketUrl: String? = hubUrl?.let { buildWebSocketUrl(it) }

    /** The token as sent to the hub: [token] without surrounding whitespace (pasted tokens often carry a newline). */
    val authToken: String = token.trim()

    init {
        if (hubUrl == null) {
            require(experimentalSshServer != null) { "either hubUrl (WebSocket) or experimentalSshServer must be configured" }
        } else {
            // None of these messages may echo the token or a header value: they end up in logs and in the UI.
            require(authToken.isNotEmpty()) { "token is required for WebSocket mode" }
            require(authToken.length <= 64) { "token longer than 64 characters is rejected by the hub" }
            require(authToken.all { it.code in 33..126 }) { "token contains characters that cannot be sent in an HTTP header (spaces, control or non-ASCII characters)" }
        }
        hubHeaders.forEachIndexed { i, (name, value) ->
            require(name.isNotEmpty() && name.all { it.code in 33..126 && it != ':' }) { "hubHeaders entry ${i + 1}: invalid header name" }
            require(value.all { it == '\t' || it.code in 32..126 }) { "hubHeaders entry ${i + 1} ('$name'): the value contains control or non-ASCII characters" }
        }
        require(isSupportedAgentVersion(agentVersion)) { "agentVersion must be semver >= 0.13.0, got '$agentVersion'" }
        if (hubUrl != null && !allowCleartextToPublicHosts) {
            require(!isCleartextToPublicAddress(hubUrl)) {
                "hubUrl is unencrypted (http/ws) and points to a public address: the token would cross the internet in clear text; use https/wss"
            }
        }
        require(connectTimeoutMs > 0 && pingIntervalMs >= 0 && verifyTimeoutMs > 0)
        caCertificatesPem?.let { pem ->
            val certs = try { CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.toByteArray())) } catch (e: CertificateException) { emptyList() }
            require(certs.isNotEmpty()) { "caCertificatesPem contains no valid PEM certificate (expected -----BEGIN CERTIFICATE----- blocks)" }
        }
    }

    /** True when the hub connection is not encrypted (`http://` / `ws://`): token and data cross the network in clear text. */
    val isCleartext: Boolean = webSocketUrl?.startsWith("ws://") ?: false

    /** Cleartext and not explicitly allowed to leave the local network: host names may only resolve to local addresses. */
    val restrictCleartextToLocalNetworks: Boolean = isCleartext && !allowCleartextToPublicHosts

    /** Replaces the token and every header value in [text] with `***`; applied to everything that reaches logs, status and results. */
    fun scrub(text: String?): String {
        var out = text ?: return ""
        for (secret in listOf(authToken, token) + hubHeaders.map { it.second }) {
            if (secret.length >= MIN_SCRUBBED_LENGTH) out = out.replace(secret, "***")
        }
        return out
    }

    private fun scrubbed(t: Throwable): Throwable {
        val message = t.message
        val cleanMessage = scrub(message)
        val cause = t.cause?.let { scrubbed(it) }
        if (cleanMessage == message && cause === t.cause) return t
        return RuntimeException("${t.javaClass.name}: $cleanMessage", cause).also { it.stackTrace = t.stackTrace }
    }

    /** [logger] with secrets removed from messages and exception messages. Internal code logs through this. */
    internal val safeLogger: AgentLogger = AgentLogger { level, message, error -> logger.log(level, scrub(message), error?.let { scrubbed(it) }) }

    /** Never prints the token or header values. */
    override fun toString(): String =
        "AgentConfig(hubUrl=${hubUrl?.replace(Regex("//[^/@]*@"), "//***@")}, token=<redacted>, hubHeaders=${hubHeaders.map { it.first }} (values redacted), " +
            "agentVersion=$agentVersion, dataDir=$dataDir, systemName=$systemName, experimentalSshServer=$experimentalSshServer, " +
            "allowCleartextToPublicHosts=$allowCleartextToPublicHosts)"

    companion object {
        /** Beszel protocol version this library implements. */
        const val DEFAULT_AGENT_VERSION = "0.21.2"
        private const val MIN_SCRUBBED_LENGTH = 4
        const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val SEMVER = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$")

        fun isSupportedAgentVersion(v: String): Boolean {
            val m = SEMVER.matchEntire(v) ?: return false
            val (maj, min, _) = m.destructured
            val major = maj.toLongOrNull() ?: return false
            val minor = min.toLongOrNull() ?: return false
            return major > 0 || minor >= 13
        }

        /**
         * True if [hubUrl] is unencrypted (`http`/`ws`) AND its host is an IP literal outside local networks/VPNs
         * ([PeerFilter.isLocalNetworkAddress]). Host names are not resolved here (no network access); they are checked
         * when connecting. False for anything unparsable (that is reported elsewhere).
         */
        fun isCleartextToPublicAddress(hubUrl: String): Boolean {
            val uri = try { URI(hubUrl.trim()) } catch (e: Exception) { return false }
            if (uri.scheme?.lowercase() !in setOf("http", "ws")) return false
            val host = uri.host ?: return false
            if (!looksLikeIpLiteral(host)) return false
            val literal = ipLiteral(host) ?: return true // OkHttp would take it as an address we cannot vouch for
            return !PeerFilter.isLocalNetworkAddress(literal)
        }

        /**
         * Hosts OkHttp connects to directly, without asking its Dns (its `canParseAsIpAddress`): digits and dots only,
         * or anything with a colon (IPv6).
         */
        internal fun looksLikeIpLiteral(host: String): Boolean {
            val h = host.removePrefix("[").removeSuffix("]")
            return h.isNotEmpty() && (h.all { it.isDigit() || it == '.' } || h.contains(':'))
        }

        /**
         * The address of an IP-literal host, never with a DNS lookup. Digits-and-dots hosts are read the way the C
         * resolver (inet_aton) reads them, short forms included ("127.1", "8.526344" = 8.8.8.8), which is the widest
         * reading anything below OkHttp could apply. Null if [host] is not a valid literal.
         */
        internal fun ipLiteral(host: String): java.net.InetAddress? {
            val h = host.removePrefix("[").removeSuffix("]")
            if (h.contains(':')) {
                if (!h.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' }) return null
                return try { java.net.InetAddress.getByName("[$h]") } catch (e: Exception) { null } // bracketed: parsed, never resolved
            }
            val parts = h.split('.')
            if (parts.size !in 1..4 || parts.any { it.isEmpty() || it.length > 10 || !it.all(Char::isDigit) }) return null
            val nums = parts.map { it.toLong() }
            if (nums.dropLast(1).any { it > 255 }) return null
            val lastBytes = 4 - (nums.size - 1)
            if (nums.last() >= (1L shl (8 * lastBytes))) return null
            val b = ByteArray(4)
            nums.dropLast(1).forEachIndexed { i, v -> b[i] = v.toByte() }
            for (i in 0 until lastBytes) b[3 - i] = (nums.last() ushr (8 * i)).toByte()
            return java.net.InetAddress.getByAddress(b)
        }

        /** Same transformation as the Go agent: https -> wss, http -> ws, path = join(base path, "api/beszel/agent-connect"). */
        fun buildWebSocketUrl(hubUrl: String): String {
            val uri = try { URI(hubUrl.trim()) } catch (e: Exception) { throw IllegalArgumentException("invalid hubUrl (not a valid URI)") }
            val scheme = when (uri.scheme?.lowercase()) {
                "https", "wss" -> "wss"
                "http", "ws" -> "ws"
                else -> throw IllegalArgumentException("hubUrl must start with http://, https://, ws:// or wss://")
            }
            val host = uri.host ?: throw IllegalArgumentException("hubUrl must include a host")
            val port = if (uri.port >= 0) ":${uri.port}" else ""
            val hostPart = host // java.net.URI already keeps the brackets of IPv6 literals
            val base = (uri.rawPath ?: "").trim('/')
            val path = if (base.isEmpty()) "api/beszel/agent-connect" else "$base/api/beszel/agent-connect"
            return "$scheme://$hostPart$port/$path"
        }

        /**
         * Parses the HUB_HEADERS format: comma/newline separated `Name: value` entries. Throws on malformed entries
         * (error messages never contain the value, it is usually a secret).
         */
        fun parseHubHeaders(raw: String): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            if (raw.isBlank()) return out
            var i = 0
            for (entry in raw.split(',', '\n', '\r').filter { it.isNotEmpty() }) {
                i++
                val idx = entry.indexOf(':')
                val name = if (idx > 0) entry.substring(0, idx).trim() else ""
                val value = if (idx > 0) entry.substring(idx + 1).trim() else ""
                require(idx > 0 && name.isNotEmpty() && name.all { it.code in 33..126 && it != ':' }) {
                    "invalid HUB_HEADERS: entry $i is not a valid 'Name: value' pair"
                }
                require(value.all { it == '\t' || it.code in 32..126 }) { "invalid HUB_HEADERS: invalid value for header '$name'" }
                out.add(name to value)
            }
            return out
        }
    }
}
