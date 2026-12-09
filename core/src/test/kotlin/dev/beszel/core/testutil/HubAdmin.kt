package dev.beszel.core.testutil

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Minimal admin client for a REAL Beszel hub (PocketBase REST API) used by the `hub`-tagged integration tests.
 * Configuration from the environment: BESZEL_HUB_URL (required), BESZEL_HUB_ADMIN_EMAIL / BESZEL_HUB_ADMIN_PASSWORD
 * (defaults of the chapter-A harness: test@example.com / beszel-test-pass-123).
 */
class HubAdmin(
    val baseUrl: String = System.getenv("BESZEL_HUB_URL") ?: error("BESZEL_HUB_URL not set"),
    private val email: String = System.getenv("BESZEL_HUB_ADMIN_EMAIL") ?: "test@example.com",
    private val password: String = System.getenv("BESZEL_HUB_ADMIN_PASSWORD") ?: "beszel-test-pass-123",
) {
    private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private val json = "application/json".toMediaType()
    private var token: String = ""
    private var userId: String = ""

    init { login() }

    private fun login() {
        val body = JsonObject().apply { addProperty("identity", email); addProperty("password", password) }
        val r = call("POST", "/api/collections/users/auth-with-password", body, auth = false)
        token = r.get("token").asString
        userId = r.getAsJsonObject("record").get("id").asString
    }

    fun call(method: String, path: String, body: JsonObject? = null, auth: Boolean = true): JsonObject {
        val rb = Request.Builder().url(baseUrl + path)
        if (auth) rb.header("Authorization", token)
        rb.method(method, body?.toString()?.toRequestBody(json) ?: if (method == "GET" || method == "DELETE") null else "".toRequestBody(json))
        http.newCall(rb.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("hub $method $path -> HTTP ${resp.code}: $text")
            return if (text.isBlank()) JsonObject() else JsonParser.parseString(text).asJsonObject
        }
    }

    /** The hub's public key in authorized_keys format (= the agent's KEY). */
    fun publicKey(): String = call("GET", "/api/beszel/info").get("key").asString

    /** Creates a system with its own WebSocket token (like adding a system in the UI). Returns the system record id. */
    fun createSystem(name: String, host: String = "127.0.0.1", port: Int = 45876, wsToken: String? = null): String {
        val body = JsonObject().apply {
            addProperty("name", name); addProperty("host", host); addProperty("port", port.toString())
            add("users", JsonArray().apply { add(userId) })
        }
        val id = call("POST", "/api/collections/systems/records", body).get("id").asString
        if (wsToken != null) {
            call("POST", "/api/collections/fingerprints/records", JsonObject().apply { addProperty("system", id); addProperty("token", wsToken) })
        }
        return id
    }

    fun system(id: String): JsonObject = call("GET", "/api/collections/systems/records/$id")

    fun deleteSystem(id: String) { try { call("DELETE", "/api/collections/systems/records/$id") } catch (e: Exception) { } }

    fun fingerprintRecord(systemId: String): JsonObject? {
        val f = URLEncoder.encode("system=\"$systemId\"", "UTF-8")
        val items = call("GET", "/api/collections/fingerprints/records?filter=$f").getAsJsonArray("items")
        return if (items.size() == 0) null else items[0].asJsonObject
    }

    fun latestStats(systemId: String, count: Int = 1): List<JsonObject> {
        val f = URLEncoder.encode("system=\"$systemId\" && type=\"1m\"", "UTF-8")
        val r = call("GET", "/api/collections/system_stats/records?filter=$f&sort=-created&perPage=$count")
        return r.getAsJsonArray("items").map { it.asJsonObject }
    }

    fun details(systemId: String): JsonObject? {
        val f = URLEncoder.encode("system=\"$systemId\"", "UTF-8")
        val items = call("GET", "/api/collections/system_details/records?filter=$f").getAsJsonArray("items")
        return if (items.size() == 0) null else items[0].asJsonObject
    }

    /** Polls until [cond] returns non-null or [timeoutMs] passes. */
    fun <T : Any> await(timeoutMs: Long, what: String, cond: () -> T?): T {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var last: Throwable? = null
        while (System.nanoTime() < end) {
            try { cond()?.let { return it } } catch (e: Exception) { last = e }
            Thread.sleep(250)
        }
        throw AssertionError("timed out after $timeoutMs ms waiting for $what" + (last?.let { " (last error: $it)" } ?: ""))
    }
}
