package dev.beszel.core.cbor

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CborTest {
    /** Regression: a tiny frame can describe an enormous tree (every 0xf6 is one boxed null in a list). */
    @Test fun decoderBoundsTheNumberOfItems() {
        val big = byteArrayOf(0x9a.toByte(), 0x00, 0x10, 0x00, 0x00) + ByteArray(0x100000) { 0xf6.toByte() } // array of 1 Mi nulls
        assertFailsWith<CborException> { CborReader.decode(big) }
        assertFailsWith<CborException> { CborReader.decode(byteArrayOf(0x83.toByte(), 1, 2, 3), maxItems = 3) }
        assertEquals(listOf(1L, 2L, 3L), CborReader.decode(byteArrayOf(0x83.toByte(), 1, 2, 3), maxItems = 4))
    }

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun unsignedIntegersUseShortestForm() {
        // RFC 8949 appendix A examples
        assertEquals("00", hex(CborWriter().uint(0).toByteArray()))
        assertEquals("17", hex(CborWriter().uint(23).toByteArray()))
        assertEquals("1818", hex(CborWriter().uint(24).toByteArray()))
        assertEquals("18ff", hex(CborWriter().uint(255).toByteArray()))
        assertEquals("190100", hex(CborWriter().uint(256).toByteArray()))
        assertEquals("19ffff", hex(CborWriter().uint(65535).toByteArray()))
        assertEquals("1a00010000", hex(CborWriter().uint(65536).toByteArray()))
        assertEquals("1a000f4240", hex(CborWriter().uint(1_000_000).toByteArray()))
        assertEquals("1b000000e8d4a51000", hex(CborWriter().uint(1_000_000_000_000).toByteArray()))
        assertEquals("1bffffffffffffffff", hex(CborWriter().unsigned(-1L).toByteArray()))
    }

    @Test fun negativeIntegersAndFloats() {
        assertEquals("20", hex(CborWriter().int(-1).toByteArray()))
        assertEquals("3863", hex(CborWriter().int(-100).toByteArray()))
        assertEquals("fb3ff199999999999a", hex(CborWriter().double(1.1).toByteArray())) // float64 is ALWAYS 8 bytes (like fxamacker default)
        assertEquals("fb4028000000000000", hex(CborWriter().double(12.0).toByteArray()))
    }

    @Test fun stringsArraysMapsSimple() {
        assertEquals("6449455446", hex(CborWriter().text("IETF").toByteArray()))
        assertEquals("4401020304", hex(CborWriter().bytes(byteArrayOf(1, 2, 3, 4)).toByteArray()))
        assertEquals("83010203", hex(CborWriter().arrayHeader(3).uint(1).uint(2).uint(3).toByteArray()))
        assertEquals("a201020304", hex(CborWriter().mapHeader(2).uint(1).uint(2).uint(3).uint(4).toByteArray()))
        assertEquals("f5f4f6", hex(CborWriter().bool(true).bool(false).nullValue().toByteArray()))
    }

    @Test fun roundTripTree() {
        val w = CborWriter().mapHeader(5)
            .uint(0).text("héllo wörld ✓")
            .uint(1).arrayHeader(3).uint(300).int(-5).double(2.5)
            .uint(2).bytes(byteArrayOf(0, 1, 2, -1))
            .uint(3).bool(true)
            .text("k").nullValue()
        val tree = CborReader.decode(w.toByteArray()).asMap()!!
        assertEquals("héllo wörld ✓", tree[0L])
        assertEquals(listOf<Any?>(300L, -5L, 2.5), tree[1L])
        assertContentEquals(byteArrayOf(0, 1, 2, -1), tree[2L] as ByteArray)
        assertEquals(true, tree[3L])
        assertTrue(tree.containsKey("k")); assertNull(tree["k"])
    }

    @Test fun decodesHalfAndSingleFloatsAndIndefiniteItems() {
        assertEquals(1.0, CborReader.decode(hex("f93c00")))
        assertEquals(-4.0, CborReader.decode(hex("f9c400")))
        assertEquals(65504.0, CborReader.decode(hex("f97bff")))
        assertEquals(100000.0, CborReader.decode(hex("fa47c35000")))
        assertEquals(listOf<Any?>(1L, 2L), CborReader.decode(hex("9f0102ff")))
        assertEquals(mapOf<Any?, Any?>(1L to 2L), CborReader.decode(hex("bf0102ff")))
        assertEquals("streaming", CborReader.decode(hex("7f657374726561646d696e67ff")))
        assertEquals(1363896240L, CborReader.decode(hex("c11a514b67b0"))) // tag skipped, value returned
    }

    @Test fun truncatedAndGarbageInputIsRejectedNotCrashing() {
        assertFailsWith<CborException> { CborReader.decode(hex("1a0001")) }
        assertFailsWith<CborException> { CborReader.decode(hex("83010203").copyOf(3)) }
        assertFailsWith<CborException> { CborReader.decode(ByteArray(0)) }
        assertFailsWith<CborException> { CborReader.decode(hex("ff")) }
        assertFailsWith<CborException> { CborReader.decode(hex("5affffffff00")) } // absurd length
        // nesting bomb
        assertFailsWith<CborException> { CborReader.decode(ByteArray(1000) { 0x81.toByte() }) }
    }

    @Test fun prefixDecodingFindsItemBoundaryForStreams() {
        val two = CborWriter().mapHeader(1).uint(0).uint(5).toByteArray() + CborWriter().uint(9).toByteArray()
        val (v, n) = CborReader.decodePrefix(two)
        assertEquals(mapOf<Any?, Any?>(0L to 5L), v)
        assertEquals(3, n)
        assertEquals(-1, CborReader.completeItemLength(two, 2))
        assertEquals(3, CborReader.completeItemLength(two, two.size))
    }
}
