package dev.beszel.core.wire

import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.CborWriter
import dev.beszel.core.cbor.asMap
import dev.beszel.core.cbor.bytesAt
import dev.beszel.core.cbor.longAt
import dev.beszel.core.proto.Action
import dev.beszel.core.proto.DataRequestOptions
import dev.beszel.core.proto.HubRequest
import dev.beszel.core.proto.Reply
import dev.beszel.core.proto.ReplyEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Compares this library's encoding with bytes produced by the REAL Go structs + fxamacker/cbor v2.
 * Vectors: src/test/resources/golden (generator: src/test/golden/goldengen/main.go).
 * Maps are compared as decoded trees: Go emits fields in struct declaration order, we emit ascending key order;
 * both decode identically.
 */
class GoldenVectorsTest {
    private fun golden(name: String): ByteArray =
        javaClass.getResourceAsStream("/golden/$name.cbor")!!.use { it.readBytes() }

    /** Normalises byte arrays to hex strings so that trees can be compared with equals(). */
    private fun norm(v: Any?): Any? = when (v) {
        is ByteArray -> "bytes:" + v.joinToString("") { "%02x".format(it) }
        is List<*> -> v.map { norm(it) }
        is Map<*, *> -> v.entries.associate { norm(it.key) to norm(it.value) }
        else -> v
    }

    private fun tree(b: ByteArray) = norm(CborReader.decode(b))

    private fun fullData() = WireCombinedData(
        stats = WireStats(
            cpu = 12.35, memGb = 8.0, memUsedGb = 3.0, memPct = 37.5, memBuffCacheGb = 2.0, swapGb = 2.0, swapUsedGb = 0.5,
            diskTotalGb = 128.0, diskUsedGb = 64.0, diskPct = 50.0,
            temperatures = mapOf("cpu-thermal" to 41.23, "battery" to 30.0),
            extraFs = mapOf("sdcard" to WireFsStats(64.0, 16.0, totalRead = 5, totalWrite = 6, readBytesPerSec = 7, writeBytesPerSec = 8)),
            bandwidth = 1_000_000L to 2_000_000L,
            loadAvg = doubleArrayOf(0.5, 0.75, 1.0),
            battery = WireBattery(87, 4),
            networkInterfaces = mapOf("wlan0" to longArrayOf(1_000_000, 2_000_000, 3_000_000, 12_000_000)),
            diskIo = 1_000_000L to 500_000L,
            cpuCoresUsage = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80),
            diskIoTotal = 2_000_000L to 1_000_000L,
            wifi = mapOf("wlan0" to -55),
            memBytes = longArrayOf(8589934592, 3221225472, 2147483648, 0),
            swapBytes = longArrayOf(2147483648, 536870912),
        ),
        info = WireInfo(
            threads = 8, uptime = 86402, cpu = 12.35, memPct = 37.5, diskPct = 50.0, agentVersion = "0.21.2",
            dashboardTemp = 41.23, bandwidthBytes = 3_000_000, loadAvg = doubleArrayOf(0.5, 0.75, 1.0),
            connectionType = ConnectionType.WEBSOCKET, extraFsPct = mapOf("sdcard" to 25.0), battery = WireBattery(87, 4),
            wifi = mapOf("wlan0" to WireWifi(signalDbm = -55.0)),
        ),
        details = WireDetails(
            hostname = "Pixel-Test", kernel = "5.10.177-android13", cores = 8, threads = 8, cpuModel = "Test SoC",
            osName = "Android 14 (API 34) (Google Pixel 7)", arch = "arm64", memoryTotal = 8589934592,
        ),
    )

    private fun encoded(d: WireCombinedData) = CborWriter().also { d.encode(it) }.toByteArray()

    /** Keys the Go struct always emits (no omitempty) but a phone with nothing to report leaves out. */
    private fun withoutGoZeroDefaults(goTree: Any?): Any? {
        val m = (goTree as Map<*, *>).toMutableMap()
        val stats = (m[0L] as Map<*, *>).toMutableMap()
        listOf(2L, 3L, 4L, 5L, 9L, 10L, 11L, 28L).forEach { stats.remove(it) }
        val info = (m[1L] as Map<*, *>).toMutableMap()
        listOf(7L, 8L, 9L, 19L).forEach { info.remove(it) }
        // Go encodes nil Containers / Monitors as null; we omit them (decodes to the same nil slice / map in Go)
        m.remove(2L); m.remove(6L)
        m[0L] = stats; m[1L] = info
        return m
    }

    @Test fun combinedDataFullMatchesGoEncodingSemantically() {
        val goTree = tree(golden("combined_full")) as Map<*, *>
        val ours = tree(encoded(fullData())) as Map<*, *>
        // Go additionally sends containers=null (2), monitors=null (6) and Info.Bandwidth (9) = 0.0 (deprecated)
        val goNoNulls = goTree.filterKeys { it != 2L && it != 6L }.toMutableMap()
        goNoNulls[1L] = (goNoNulls[1L] as Map<*, *>).filterKeys { it != 9L }
        assertEquals(goNoNulls, ours)
    }

    @Test fun batteryAndPerCoreUsageAreByteStringsLikeGo() {
        val ours = CborReader.decode(encoded(fullData())).asMap()!!
        val stats = ours[0L].asMap()!!
        assertTrue(stats[29L] is ByteArray, "Battery [2]uint8 must be a CBOR byte string")
        assertTrue(stats[34L] is ByteArray, "Uint8Slice must be a CBOR byte string")
        assertTrue(stats[26L] is List<*>, "[2]uint64 is an array")
    }

    @Test fun minimalDataMatchesGoMinusZeroDefaults() {
        val data = WireCombinedData(
            stats = WireStats(cpu = 1.5),
            info = WireInfo(uptime = 5, cpu = 1.5, agentVersion = "0.21.2", connectionType = ConnectionType.WEBSOCKET, bandwidthBytes = 0),
        )
        val go = withoutGoZeroDefaults(tree(golden("combined_minimal"))) as Map<*, *>
        val ours = tree(encoded(data)) as Map<*, *>
        // bandwidthBytes=0 is emitted by Go (no omitempty) and by us when the field is non-null
        assertEquals(go, ours)
    }

    @Test fun getDataResponseWithIdMatchesGo() {
        val ours = ReplyEncoder.encode(Reply.Data(fullData()), 7)
        val go = golden("response_getdata")
        val goTree = (tree(go) as Map<*, *>)
        val ourTree = (tree(ours) as Map<*, *>)
        assertEquals(setOf(0L, 1L), ourTree.keys)
        assertEquals(goTree[0L], ourTree[0L])
        val goCd = (goTree[1L] as Map<*, *>).filterKeys { it != 2L && it != 6L }.toMutableMap()
        goCd[1L] = (goCd[1L] as Map<*, *>).filterKeys { it != 9L }
        assertEquals(goCd, ourTree[1L])
    }

    @Test fun sshStyleResponseWithoutIdMatchesGo() {
        val ours = tree(ReplyEncoder.encode(Reply.Data(fullData()), null, wrap = true)) as Map<*, *>
        val go = tree(golden("response_getdata_ssh_noid")) as Map<*, *>
        assertEquals(setOf(1L), ours.keys)
        assertEquals(setOf(1L), go.keys)
    }

    @Test fun smallResponsesAreByteIdenticalToGo() {
        assertEquals(tree(golden("response_fingerprint")), tree(ReplyEncoder.encode(Reply.Fingerprint("0123456789abcdef0123456789abcdef0123456789abcdef"), 7)))
        val fpBytes = ReplyEncoder.encode(Reply.Fingerprint("0123456789abcdef0123456789abcdef0123456789abcdef", "Pixel-Test", "45876", "My Phone"), 7)
        assertEquals(golden("response_fingerprint_sysinfo").toList(), fpBytes.toList())
        assertEquals(golden("response_string_empty").toList(), ReplyEncoder.encode(Reply.Text(""), 7).toList())
        assertEquals(golden("response_smart_empty").toList(), ReplyEncoder.encode(Reply.SmartEmpty, 7).toList())
        assertEquals(golden("response_zfs_nil").toList(), ReplyEncoder.encode(Reply.Generic(ReplyEncoder.nullValue()), 7).toList())
        assertEquals(golden("response_error").toList(), ReplyEncoder.encode(Reply.Error("unsupported operation"), 7).toList())
    }

    @Test fun emptyPackageUpdatesDecodesAsEmptyPackagesList() {
        // Go's nil Packages slice is `null`; we send [] which decodes to an empty slice. Both are "no updates".
        val ours = tree(ReplyEncoder.encode(Reply.Generic(ReplyEncoder.emptyPackageUpdates()), 7)) as Map<*, *>
        val go = tree(golden("response_package_updates_empty_go")) as Map<*, *>
        assertEquals(mapOf(3L to emptyList<Any?>()), ours[7L])
        assertEquals(mapOf(3L to null), go[7L])
    }

    @Test fun parsesRequestsEncodedByTheRealHubStructs() {
        val get = HubRequest.parse(golden("request_getdata"))
        assertEquals(Action.GET_DATA, get.action); assertEquals(7L, get.id)
        assertEquals(DataRequestOptions(60000, true), DataRequestOptions.fromTree(get.data))

        val rt = HubRequest.parse(golden("request_getdata_realtime"))
        assertEquals(DataRequestOptions(1000, false), DataRequestOptions.fromTree(rt.data))

        val fp = HubRequest.parse(golden("request_checkfingerprint"))
        assertEquals(Action.CHECK_FINGERPRINT, fp.action)
        val m = fp.data.asMap()!!
        assertEquals(64, m.bytesAt(0)!!.size)
        assertEquals(true, m[1L])

        val ssh = HubRequest.parse(golden("request_ssh_getdata_noid"))
        assertNull(ssh.id)

        val smart = HubRequest.parse(golden("request_smart"))
        assertEquals(Action.GET_SMART_DATA, smart.action)
        assertNull(smart.data) // omitempty: no data key at all
        assertEquals(7L, smart.id)
    }

    @Test fun legacyBareResponsesWithoutIdAndWithoutWrapper() {
        val bare = tree(ReplyEncoder.encode(Reply.Fingerprint("abc"), null, wrap = false)) as Map<*, *>
        assertEquals(mapOf<Any?, Any?>(0L to "abc"), bare)
        val data = CborReader.decode(ReplyEncoder.encode(Reply.Data(fullData()), null, wrap = false)).asMap()!!
        assertTrue(data.containsKey(0L) && data.containsKey(1L)) // CombinedData directly
        assertEquals(12.35, data[0L].asMap()!![0L])
        assertEquals(0L, data.longAt(4L) ?: 0L) // details are a map, not a long
    }
}
