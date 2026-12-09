package dev.beszel.core.crypto

import com.google.crypto.tink.subtle.Ed25519Sign
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HubKeysTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Produced by the real Go side: golang.org/x/crypto/ssh ed25519 signer, exactly the call the hub makes
    // (ssh.Signer.Sign(nil, []byte(token)) -> Blob). See core/src/test/golden/goldengen `sig`.
    private val goKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIE4IhJFgyX2mQthiaylj/e4hu2kwZ3I78cADcSIvEr94"
    private val goToken = "test-token-abc123"
    private val goSig = hex("3b7ab2a8cb4c45adea2145908e0d4e6886a0eab1ba528bc4fafc0db44edb2ff80badc14a967cf40e14a9506d8f03e3a8aa003453840470e200d6dd9530089e0f")

    private fun keyLine(pub: ByteArray, comment: String = "") =
        "ssh-ed25519 " + Base64.getEncoder().encodeToString(SshWire.blob { string("ssh-ed25519"); string(pub) }) + comment

    @Test fun acceptsSignatureMadeByGoSshLibrary() {
        val v = HubVerifier(goKey)
        assertTrue(v.verifyToken(goToken, goSig))
    }

    @Test fun rejectsWrongTokenTamperedSignatureWrongLengthAndWrongKey() {
        val v = HubVerifier(goKey)
        assertFalse(v.verifyToken("test-token-abc124", goSig), "different token")
        assertFalse(v.verifyToken(goToken, goSig.copyOf().also { it[10] = (it[10] + 1).toByte() }), "bit flip")
        assertFalse(v.verifyToken(goToken, goSig.copyOf(63)), "short signature")
        assertFalse(v.verifyToken(goToken, goSig + byteArrayOf(0)), "long signature")
        assertFalse(v.verifyToken(goToken, ByteArray(0)), "empty signature")
        assertFalse(v.verifyToken(goToken, ByteArray(64)), "zero signature")
        val other = Ed25519Sign.KeyPair.newKeyPair()
        assertFalse(HubVerifier(keyLine(other.publicKey)).verifyToken(goToken, goSig), "signature from another key")
    }

    @Test fun roundTripWithOwnKeyAndMultipleKeysAnyMayMatch() {
        val a = Ed25519Sign.KeyPair.newKeyPair()
        val b = Ed25519Sign.KeyPair.newKeyPair()
        val sigB = Ed25519Sign(b.privateKey).sign("tok".toByteArray())
        val v = HubVerifier(keyLine(a.publicKey, " first\n") + "\n# comment\n\n" + keyLine(b.publicKey, " second hub"))
        assertEquals(2, v.keys().size)
        assertTrue(v.verifyToken("tok", sigB))
        assertFalse(v.verifyToken("tok2", sigB))
    }

    @Test fun parsesRealisticAuthorizedKeysText() {
        val keys = HubPublicKey.parseAuthorizedKeys("\n# my hub\n$goKey\n\n")
        assertEquals(1, keys.size)
        assertEquals(32, keys[0].raw.size)
        assertContentEquals(Base64.getDecoder().decode(goKey.substringAfter(' ')), keys[0].sshBlob())
        // trailing comment and CRLF line endings
        assertEquals(1, HubPublicKey.parseAuthorizedKeys("$goKey beszel@hub\r\n").size)
    }

    @Test fun malformedOrUnsupportedKeysAreErrorsNotSilentlyIgnored() {
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("") }
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("# only comment") }
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("not a key") }
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("ssh-ed25519") }
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("ssh-ed25519 !!!notbase64!!!") }
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("ssh-ed25519 AAAA") }
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAAAgQC7 old-key") }
        // a valid key line followed by garbage: the whole text is rejected (the Go agent also fails on any bad line)
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys("$goKey\ngarbage") }
        // blob claims ed25519 but carries 31 bytes
        val short = "ssh-ed25519 " + Base64.getEncoder().encodeToString(SshWire.blob { string("ssh-ed25519"); string(ByteArray(31)) })
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys(short) }
        // blob type mismatch
        val mism = "ssh-ed25519 " + Base64.getEncoder().encodeToString(SshWire.blob { string("ssh-rsa"); string(ByteArray(32)) })
        assertFailsWith<HubKeyException> { HubPublicKey.parseAuthorizedKeys(mism) }
    }
}
