package dev.beszel.core.ssh

import com.google.crypto.tink.aead.internal.Poly1305
import java.io.IOException
import java.security.MessageDigest

/** RFC 8439 ChaCha20 block function and keystream XOR (32-bit counter, 96-bit nonce). */
internal object ChaCha20 {
    private val SIGMA = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)

    private fun le(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    fun block(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val s = IntArray(16)
        for (i in 0 until 4) s[i] = SIGMA[i]
        for (i in 0 until 8) s[4 + i] = le(key, i * 4)
        s[12] = counter
        for (i in 0 until 3) s[13 + i] = le(nonce, i * 4)
        val x = s.copyOf()
        repeat(10) {
            quarter(x, 0, 4, 8, 12); quarter(x, 1, 5, 9, 13); quarter(x, 2, 6, 10, 14); quarter(x, 3, 7, 11, 15)
            quarter(x, 0, 5, 10, 15); quarter(x, 1, 6, 11, 12); quarter(x, 2, 7, 8, 13); quarter(x, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = x[i] + s[i]
            out[i * 4] = v.toByte(); out[i * 4 + 1] = (v ushr 8).toByte(); out[i * 4 + 2] = (v ushr 16).toByte(); out[i * 4 + 3] = (v ushr 24).toByte()
        }
        return out
    }

    /** XORs [data] with the keystream starting at block [counter]; returns a new array. */
    fun xor(key: ByteArray, nonce: ByteArray, counter: Int, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var block = counter
        var i = 0
        while (i < data.size) {
            val ks = block(key, block++, nonce)
            val n = minOf(64, data.size - i)
            for (j in 0 until n) out[i + j] = (data[i + j].toInt() xor ks[j].toInt()).toByte()
            i += n
        }
        return out
    }
}

/**
 * The `chacha20-poly1305@openssh.com` packet cipher (OpenSSH PROTOCOL.chacha20poly1305), one instance per direction.
 *
 * The 64 byte key is K_2 (payload, first 32 bytes) || K_1 (length field, last 32 bytes). The OpenSSH nonce is the
 * 64-bit packet sequence number; with a 64-bit counter that never passes 2^32 this is exactly the RFC 8439 cipher with
 * the 96-bit nonce `0000 || seq`. Wire layout of a packet: `E_K1(length:4) || E_K2(padlen || payload || padding) || tag:16`
 * where tag = Poly1305(first 32 keystream bytes of K_2 block 0, everything before the tag).
 */
internal class ChaCha20Poly1305Ssh(key: ByteArray) {
    init { require(key.size == 64) }
    private val payloadKey = key.copyOfRange(0, 32)
    private val lengthKey = key.copyOfRange(32, 64)

    private fun nonce(seq: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[11 - i] = (seq ushr (8 * i)).toByte()
        return n
    }

    fun decryptLength(seq: Long, encryptedLength: ByteArray): Int {
        val p = ChaCha20.xor(lengthKey, nonce(seq), 0, encryptedLength)
        val v = ((p[0].toLong() and 0xff) shl 24) or ((p[1].toLong() and 0xff) shl 16) or ((p[2].toLong() and 0xff) shl 8) or (p[3].toLong() and 0xff)
        return if (v > Int.MAX_VALUE) -1 else v.toInt()
    }

    /** Authenticates and decrypts; [encryptedBody] excludes the tag. */
    fun open(seq: Long, encryptedLength: ByteArray, encryptedBody: ByteArray, tag: ByteArray): ByteArray {
        val n = nonce(seq)
        val polyKey = ChaCha20.block(payloadKey, 0, n).copyOf(32)
        val expected = Poly1305.computeMac(polyKey, encryptedLength + encryptedBody)
        if (!MessageDigest.isEqual(expected, tag)) throw IOException("SSH packet authentication failed")
        return ChaCha20.xor(payloadKey, n, 1, encryptedBody)
    }

    /** [body] = padlen || payload || padding; returns the full wire packet. */
    fun seal(seq: Long, body: ByteArray): ByteArray {
        val n = nonce(seq)
        val len = ByteArray(4) { (body.size ushr (24 - 8 * it)).toByte() }
        val encLen = ChaCha20.xor(lengthKey, n, 0, len)
        val encBody = ChaCha20.xor(payloadKey, n, 1, body)
        val polyKey = ChaCha20.block(payloadKey, 0, n).copyOf(32)
        val tag = Poly1305.computeMac(polyKey, encLen + encBody)
        return encLen + encBody + tag
    }

    companion object { const val TAG_SIZE = 16 }
}
