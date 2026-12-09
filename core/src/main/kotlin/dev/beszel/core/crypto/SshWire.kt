package dev.beszel.core.crypto

import java.io.ByteArrayOutputStream

/** SSH wire primitives (RFC 4251 section 5): uint32, string, mpint, name-list, boolean. */
object SshWire {
    class Writer {
        private val out = ByteArrayOutputStream()
        fun byte(v: Int): Writer { out.write(v); return this }
        fun bool(v: Boolean): Writer = byte(if (v) 1 else 0)
        fun uint32(v: Long): Writer {
            out.write((v ushr 24).toInt() and 0xff); out.write((v ushr 16).toInt() and 0xff)
            out.write((v ushr 8).toInt() and 0xff); out.write(v.toInt() and 0xff); return this
        }
        fun raw(b: ByteArray, off: Int = 0, len: Int = b.size - off): Writer { out.write(b, off, len); return this }
        fun string(b: ByteArray): Writer { uint32(b.size.toLong()); return raw(b) }
        fun string(s: String): Writer = string(s.toByteArray(Charsets.UTF_8))
        fun nameList(names: List<String>): Writer = string(names.joinToString(","))
        /** Unsigned big-endian value as mpint (positive: leading zero byte if top bit set, no redundant zeros). */
        fun mpint(unsignedBigEndian: ByteArray): Writer {
            var i = 0
            while (i < unsignedBigEndian.size && unsignedBigEndian[i].toInt() == 0) i++
            val trimmed = unsignedBigEndian.copyOfRange(i, unsignedBigEndian.size)
            if (trimmed.isEmpty()) return uint32(0)
            return if (trimmed[0].toInt() < 0) { uint32(trimmed.size + 1L); byte(0); raw(trimmed) } else string(trimmed)
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    class Reader(private val d: ByteArray, private var pos: Int = 0, private val end: Int = d.size) {
        fun remaining() = end - pos
        fun position() = pos
        fun byte(): Int { check(1); return d[pos++].toInt() and 0xff }
        fun bool(): Boolean = byte() != 0
        fun uint32(): Long {
            check(4)
            val v = ((d[pos].toLong() and 0xff) shl 24) or ((d[pos + 1].toLong() and 0xff) shl 16) or
                ((d[pos + 2].toLong() and 0xff) shl 8) or (d[pos + 3].toLong() and 0xff)
            pos += 4; return v
        }
        fun bytes(n: Int): ByteArray { check(n); val b = d.copyOfRange(pos, pos + n); pos += n; return b }
        fun string(): ByteArray {
            val n = uint32()
            if (n > remaining()) throw IllegalArgumentException("string length $n exceeds data")
            return bytes(n.toInt())
        }
        fun text(): String = String(string(), Charsets.UTF_8)
        fun nameList(): List<String> { val s = text(); return if (s.isEmpty()) emptyList() else s.split(',') }
        fun rest(): ByteArray = bytes(remaining())
        private fun check(n: Int) { if (n < 0 || n > remaining()) throw IllegalArgumentException("truncated SSH data") }
    }

    inline fun blob(body: Writer.() -> Unit): ByteArray = Writer().apply(body).toByteArray()
}
