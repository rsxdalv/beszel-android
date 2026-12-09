package dev.beszel.core.crypto

import com.google.crypto.tink.subtle.Ed25519Verify
import java.util.Base64

/** Thrown when the configured hub public key text cannot be used. */
class HubKeyException(message: String) : IllegalArgumentException(message)

/** An Ed25519 public key as found in the hub's `authorized_keys` text ("ssh-ed25519 AAAA... comment"). */
class HubPublicKey(val raw: ByteArray) {
    init { require(raw.size == 32) { "ed25519 public key must be 32 bytes" } }

    /** Verifies [signature] (64 raw ed25519 bytes, the "Blob" of the SSH signature the hub sends) over [message]. */
    fun verify(signature: ByteArray, message: ByteArray): Boolean {
        if (signature.size != Ed25519Verify.SIGNATURE_LEN) return false
        return try { Ed25519Verify(raw).verify(signature, message); true } catch (e: java.security.GeneralSecurityException) { false }
    }

    /** SSH wire encoding of the key: string "ssh-ed25519" || string key. */
    fun sshBlob(): ByteArray = SshWire.blob { string(ALGO.toByteArray()); string(raw) }

    override fun equals(other: Any?) = other is HubPublicKey && raw.contentEquals(other.raw)
    override fun hashCode() = raw.contentHashCode()

    companion object {
        const val ALGO = "ssh-ed25519"

        /**
         * Parses `authorized_keys` text like the Go agent's ParseKeys: one key per line, blank lines and `#` comments
         * ignored, trailing comment text allowed. Only ssh-ed25519 keys are accepted (that is what a Beszel hub
         * generates); any other key type or a malformed line is an error, never silently skipped.
         */
        fun parseAuthorizedKeys(text: String): List<HubPublicKey> {
            val keys = ArrayList<HubPublicKey>()
            for (rawLine in text.split('\n', '\r')) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"))
                val idx = parts.indexOfFirst { it.startsWith("ssh-") || it.startsWith("ecdsa-") || it.startsWith("sk-") }
                if (idx < 0 || idx + 1 >= parts.size) throw HubKeyException("not an authorized_keys line: ${line.take(40)}")
                val type = parts[idx]
                if (type != ALGO) throw HubKeyException("unsupported hub key type '$type' (only ssh-ed25519)")
                val blob = try { Base64.getDecoder().decode(parts[idx + 1]) } catch (e: IllegalArgumentException) {
                    throw HubKeyException("invalid base64 in hub key")
                }
                val r = SshWire.Reader(blob)
                val algo = try { String(r.string(), Charsets.US_ASCII) } catch (e: Exception) { throw HubKeyException("malformed hub key blob") }
                val key = try { r.string() } catch (e: Exception) { throw HubKeyException("malformed hub key blob") }
                if (algo != ALGO || key.size != 32 || r.remaining() != 0) throw HubKeyException("malformed ssh-ed25519 key")
                keys.add(HubPublicKey(key))
            }
            if (keys.isEmpty()) throw HubKeyException("no hub public key given")
            return keys
        }
    }
}

/** The agent-side check of the hub's challenge answer: the hub signs the agent's token with its ed25519 key. */
class HubVerifier(private val keys: List<HubPublicKey>) {
    init { require(keys.isNotEmpty()) { "at least one hub key required" } }
    constructor(authorizedKeysText: String) : this(HubPublicKey.parseAuthorizedKeys(authorizedKeysText))

    /** True if any configured key signed [token] (UTF-8 bytes) with [signature]. */
    fun verifyToken(token: String, signature: ByteArray): Boolean =
        keys.any { it.verify(signature, token.toByteArray(Charsets.UTF_8)) }

    fun keys(): List<HubPublicKey> = keys
}
