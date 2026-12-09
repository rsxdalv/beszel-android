package dev.beszel.core.proto

import dev.beszel.core.cbor.CborException
import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.CborWriter
import dev.beszel.core.cbor.asMap
import dev.beszel.core.cbor.boolAt
import dev.beszel.core.cbor.longAt
import dev.beszel.core.wire.WireCombinedData
import dev.beszel.core.wire.buildMap
import dev.beszel.core.wire.encode

/** `common.WebSocketAction` (internal/common/common-ws.go). */
object Action {
    const val GET_DATA = 0
    const val CHECK_FINGERPRINT = 1
    const val GET_CONTAINER_LOGS = 2
    const val GET_CONTAINER_INFO = 3
    const val GET_SMART_DATA = 4
    const val GET_SYSTEMD_INFO = 5
    const val GET_ZFS_DATA = 6
    const val SYNC_NETWORK_MONITORS = 7
    const val GET_PACKAGE_UPDATES = 8
    const val GET_SYSTEMD_LOGS = 9
}

/** `HubRequest[cbor.RawMessage]`: {0: action, 1: data (any CBOR item), 2: id}. */
class HubRequest(val action: Int, val data: Any?, val id: Long?) {
    companion object {
        fun parse(bytes: ByteArray, maxItems: Int = CborReader.DEFAULT_MAX_ITEMS): HubRequest = fromTree(CborReader.decode(bytes, maxItems))

        fun fromTree(tree: Any?): HubRequest {
            val m = tree.asMap() ?: throw CborException("request is not a map")
            val action = m.longAt(0) ?: throw CborException("request has no action")
            if (action < 0 || action > 255) throw CborException("bad action $action")
            val id = m.longAt(2)
            return HubRequest(action.toInt(), m[1L], id)
        }
    }
}

/** `DataRequestOptions`: {0: CacheTimeMs (uint16), 1: IncludeDetails}. */
data class DataRequestOptions(val cacheTimeMs: Int = DEFAULT_CACHE_TIME_MS, val includeDetails: Boolean = false) {
    companion object {
        const val DEFAULT_CACHE_TIME_MS = 60_000

        /** Lenient like the Go agent (`_ = cbor.Unmarshal(...)`): anything unparseable means defaults (cache time 0). */
        fun fromTree(data: Any?): DataRequestOptions {
            val m = data.asMap() ?: return DataRequestOptions(cacheTimeMs = 0)
            return DataRequestOptions((m.longAt(0) ?: 0L).coerceIn(0, 65535).toInt(), m.boolAt(1) ?: false)
        }
    }
}

/** What the agent answers to one hub request. Encoded by [ReplyEncoder]. */
sealed class Reply {
    class Data(val data: WireCombinedData) : Reply()
    class Fingerprint(val fingerprint: String, val hostname: String? = null, val port: String? = null, val name: String? = null) : Reply()
    class Text(val text: String) : Reply()
    /** AgentResponse.Data: an already CBOR-encoded value (new-style endpoints). */
    class Generic(val encoded: ByteArray) : Reply()
    /** SMART endpoint with no devices: AgentResponse.SmartData = {} (what the Go agent sends without smartctl). */
    object SmartEmpty : Reply()
    class Error(val message: String) : Reply()
}

object ReplyEncoder {
    /**
     * Encodes a reply like `newAgentResponse` (agent/response.go).
     *  - [id] != null: wrapped AgentResponse {0: id, <typed field>} — always the case for hubs >= 0.13 over WebSocket.
     *  - [id] == null and [wrap] == false: legacy bare payload (WebSocket request without id).
     *  - [id] == null and [wrap] == true: SSH style AgentResponse without id.
     */
    fun encode(reply: Reply, id: Long?, wrap: Boolean = true): ByteArray {
        val w = CborWriter()
        if (id == null && !wrap) {
            when (reply) {
                is Reply.Data -> reply.data.encode(w)
                is Reply.Fingerprint -> encodeFingerprint(w, reply)
                is Reply.Text -> w.text(reply.text)
                is Reply.Generic -> w.raw(reply.encoded)
                Reply.SmartEmpty -> w.mapHeader(0)
                is Reply.Error -> w.buildMap { put(3) { text(reply.message) } }
            }
            return w.toByteArray()
        }
        w.buildMap {
            if (id != null) put(0) { uint(id) }
            when (reply) {
                is Reply.Data -> put(1) { reply.data.encode(this) }
                is Reply.Fingerprint -> put(2) { encodeFingerprint(this, reply) }
                is Reply.Error -> put(3) { text(reply.message) }
                is Reply.Text -> put(4) { text(reply.text) }
                Reply.SmartEmpty -> put(5) { mapHeader(0) }
                is Reply.Generic -> put(7) { raw(reply.encoded) }
            }
        }
        return w.toByteArray()
    }

    private fun encodeFingerprint(w: CborWriter, f: Reply.Fingerprint) = w.buildMap {
        put(0) { text(f.fingerprint) }
        if (!f.hostname.isNullOrEmpty()) put(1) { text(f.hostname!!) }
        if (!f.port.isNullOrEmpty()) put(2) { text(f.port!!) }
        if (!f.name.isNullOrEmpty()) put(3) { text(f.name!!) }
    }

    /** `system.PackageUpdates{}` with no packages: {3: []}. */
    fun emptyPackageUpdates(): ByteArray = CborWriter().buildMap { put(3) { arrayHeader(0) } }.toByteArray()

    /** `monitor.SyncResponse{}` with no result: {}. */
    fun emptySyncResponse(): ByteArray = CborWriter().mapHeader(0).toByteArray()

    fun nullValue(): ByteArray = CborWriter().nullValue().toByteArray()
}
