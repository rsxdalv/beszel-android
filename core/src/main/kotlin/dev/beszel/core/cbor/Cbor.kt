package dev.beszel.core.cbor

import java.io.ByteArrayOutputStream

/*
 * Minimal CBOR (RFC 8949) writer + reader, hand written on purpose:
 *  - the Beszel wire format only uses integer-keyed maps, arrays, text/byte strings, uints, bool, float64;
 *  - we need exact control over what the Go hub (fxamacker/cbor v2) sees: float64 always as 8 bytes, [N]uint8 as
 *    byte strings, omitempty/omitzero done by the caller, map keys as plain integers;
 *  - no reflection / annotation processor / compiler plugin, ~300 lines, no dependency, nothing Android-specific.
 */

open class CborException(message: String) : Exception(message)

/** Streaming CBOR encoder. Definite lengths only (what fxamacker emits by default). */
class CborWriter {
    private val out = ByteArrayOutputStream(256)

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun head(major: Int, value: Long) {
        val m = major shl 5
        when {
            value < 0 -> { // unsigned 64-bit above Long.MAX_VALUE
                out.write(m or 27); for (i in 7 downTo 0) out.write((value ushr (8 * i)).toInt() and 0xff)
            }
            value < 24 -> out.write(m or value.toInt())
            value <= 0xff -> { out.write(m or 24); out.write(value.toInt()) }
            value <= 0xffff -> { out.write(m or 25); out.write((value shr 8).toInt()); out.write(value.toInt() and 0xff) }
            value <= 0xffffffffL -> {
                out.write(m or 26); for (i in 3 downTo 0) out.write((value ushr (8 * i)).toInt() and 0xff)
            }
            else -> { out.write(m or 27); for (i in 7 downTo 0) out.write((value ushr (8 * i)).toInt() and 0xff) }
        }
    }

    /** Non-negative integer (use [unsigned] for uint64 values >= 2^63 held in a Long). */
    fun uint(v: Long): CborWriter { require(v >= 0) { "negative" }; head(0, v); return this }

    /** uint64 held as raw bits in a Long. */
    fun unsigned(v: Long): CborWriter { head(0, v); return this }

    fun int(v: Long): CborWriter { if (v >= 0) head(0, v) else head(1, -1 - v); return this }

    fun double(v: Double): CborWriter {
        out.write(0xfb)
        val b = java.lang.Double.doubleToRawLongBits(v)
        for (i in 7 downTo 0) out.write((b ushr (8 * i)).toInt() and 0xff)
        return this
    }

    /** [double] for wire data: NaN/Infinity (a bad sensor reading) become 0, the hub would drop a record it cannot store. */
    fun finiteDouble(v: Double): CborWriter = double(if (v.isFinite()) v else 0.0)

    fun bool(v: Boolean): CborWriter { out.write(if (v) 0xf5 else 0xf4); return this }
    fun nullValue(): CborWriter { out.write(0xf6); return this }

    fun text(s: String): CborWriter {
        val b = s.toByteArray(Charsets.UTF_8)
        head(3, b.size.toLong()); out.write(b, 0, b.size); return this
    }

    fun bytes(b: ByteArray): CborWriter { head(2, b.size.toLong()); out.write(b, 0, b.size); return this }

    fun arrayHeader(n: Int): CborWriter { head(4, n.toLong()); return this }
    fun mapHeader(n: Int): CborWriter { head(5, n.toLong()); return this }

    /** Embed an already-encoded CBOR item (Go's cbor.RawMessage). */
    fun raw(encoded: ByteArray): CborWriter { out.write(encoded, 0, encoded.size); return this }

    /** Map with integer keys; callers pass only entries that are present (omitempty is the caller's job). */
    inline fun intMap(entries: Int, body: IntMapScope.() -> Unit): CborWriter {
        mapHeader(entries)
        IntMapScope(this).body()
        return this
    }

    class IntMapScope(val w: CborWriter) {
        inline fun key(k: Int, value: CborWriter.() -> Unit) { w.uint(k.toLong()); w.value() }
    }
}

/**
 * Decoded CBOR value tree. Mapping: uint/negint -> Long, byte string -> ByteArray, text -> String, array -> List,
 * map -> LinkedHashMap (keys are the decoded key values, i.e. Long for integer keys), bool, null/undefined -> null,
 * floats (16/32/64 bit) -> Double. Tags are skipped.
 */
object CborReader {
    /** Items (every scalar, array and map counts once) a decoded tree may contain unless the caller asks for less. */
    const val DEFAULT_MAX_ITEMS = 100_000

    /** Decodes one item; throws [CborException] if it holds more than [maxItems] items (a tiny frame can describe a huge tree). */
    fun decode(data: ByteArray, maxItems: Int = DEFAULT_MAX_ITEMS): Any? {
        val r = Reader(data, data.size, maxItems)
        val v = r.item(0)
        return v
    }

    /** Decodes one item from the start of [data] and returns it plus the number of bytes consumed. */
    fun decodePrefix(data: ByteArray, length: Int = data.size): Pair<Any?, Int> {
        val r = Reader(data, length)
        val v = r.item(0)
        return v to r.pos
    }

    /** Returns the length of the first complete item, or -1 if [data] holds only a partial item. */
    fun completeItemLength(data: ByteArray, length: Int): Int =
        try { Reader(data, length).also { it.item(0) }.pos } catch (e: Truncated) { -1 }

    private object Break
    private class Truncated : CborException("truncated CBOR")

    private class Reader(val d: ByteArray, val end: Int = d.size, val maxItems: Int = DEFAULT_MAX_ITEMS) {
        var pos = 0
        private var items = 0
        private val maxDepth = 64

        private fun u8(): Int { if (pos >= end) throw Truncated(); return d[pos++].toInt() and 0xff }

        private fun uintN(n: Int): Long {
            var v = 0L
            repeat(n) { v = (v shl 8) or u8().toLong() }
            return v
        }

        private fun arg(info: Int): Long = when {
            info < 24 -> info.toLong()
            info == 24 -> uintN(1)
            info == 25 -> uintN(2)
            info == 26 -> uintN(4)
            info == 27 -> uintN(8)
            else -> throw CborException("bad additional info $info")
        }

        private fun len(v: Long): Int {
            if (v < 0 || v > Int.MAX_VALUE) throw CborException("length too large")
            return v.toInt()
        }

        private fun take(n: Int): ByteArray {
            if (n > end - pos) throw Truncated()
            val b = d.copyOfRange(pos, pos + n); pos += n; return b
        }

        fun item(depth: Int): Any? {
            val v = itemOrBreak(depth)
            if (v === Break) throw CborException("unexpected break")
            return v
        }

        private fun itemOrBreak(depth: Int): Any? {
            if (depth > maxDepth) throw CborException("nesting too deep")
            if (++items > maxItems) throw CborException("too many items")
            val ib = u8()
            val major = ib shr 5
            val info = ib and 0x1f
            when (major) {
                0 -> { val v = arg(info); if (v < 0) throw CborException("uint exceeds Long"); return v }
                1 -> { val v = arg(info); if (v < 0) throw CborException("negint exceeds Long"); return -1 - v }
                2, 3 -> {
                    val bytes: ByteArray = if (info == 31) {
                        val bo = ByteArrayOutputStream()
                        while (true) {
                            val chunk = itemOrBreak(depth + 1)
                            if (chunk === Break) break
                            bo.write(chunk as? ByteArray ?: (chunk as? String)?.toByteArray(Charsets.UTF_8)
                                ?: throw CborException("bad chunk"))
                        }
                        bo.toByteArray()
                    } else take(len(arg(info)))
                    return if (major == 2) bytes else String(bytes, Charsets.UTF_8)
                }
                4 -> {
                    val list = ArrayList<Any?>()
                    if (info == 31) {
                        while (true) { val v = itemOrBreak(depth + 1); if (v === Break) break; list.add(v) }
                    } else {
                        val n = len(arg(info))
                        repeat(n) { list.add(item(depth + 1)) }
                    }
                    return list
                }
                5 -> {
                    val map = LinkedHashMap<Any?, Any?>()
                    if (info == 31) {
                        while (true) {
                            val k = itemOrBreak(depth + 1); if (k === Break) break
                            map[k] = item(depth + 1)
                        }
                    } else {
                        val n = len(arg(info))
                        repeat(n) { val k = item(depth + 1); map[k] = item(depth + 1) }
                    }
                    return map
                }
                6 -> { arg(info); return item(depth + 1) }
                else -> when (info) {
                    20 -> return false
                    21 -> return true
                    22, 23 -> return null
                    25 -> return halfToDouble(uintN(2).toInt())
                    26 -> return java.lang.Float.intBitsToFloat(uintN(4).toInt()).toDouble()
                    27 -> return java.lang.Double.longBitsToDouble(uintN(8))
                    31 -> return Break
                    in 0..19 -> return null
                    24 -> { u8(); return null }
                    else -> throw CborException("bad simple value $info")
                }
            }
        }

        private fun halfToDouble(h: Int): Double {
            val exp = (h shr 10) and 0x1f
            val mant = h and 0x3ff
            val v = when (exp) {
                0 -> mant * Math.pow(2.0, -24.0)
                31 -> if (mant == 0) Double.POSITIVE_INFINITY else Double.NaN
                else -> (mant + 1024) * Math.pow(2.0, (exp - 25).toDouble())
            }
            return if (h and 0x8000 != 0) -v else v
        }
    }
}

// ---- small typed accessors for decoded trees (used by request parsing and tests) ----

@Suppress("UNCHECKED_CAST")
fun Any?.asMap(): Map<Any?, Any?>? = this as? Map<Any?, Any?>

@Suppress("UNCHECKED_CAST")
fun Any?.asList(): List<Any?>? = this as? List<Any?>

fun Map<Any?, Any?>.longAt(key: Long): Long? = (this[key] as? Long)
fun Map<Any?, Any?>.boolAt(key: Long): Boolean? = (this[key] as? Boolean)
fun Map<Any?, Any?>.textAt(key: Long): String? = (this[key] as? String)
fun Map<Any?, Any?>.bytesAt(key: Long): ByteArray? = (this[key] as? ByteArray)
