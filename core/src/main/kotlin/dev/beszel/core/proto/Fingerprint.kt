package dev.beszel.core.proto

import dev.beszel.core.DeviceInfo
import java.io.File
import java.security.MessageDigest

/**
 * The agent fingerprint (agent/fingerprint.go): `hex(sha256(machine id)[:24])`, persisted in `<dataDir>/fingerprint`.
 * The hub binds a token to the fingerprint on first connect and refuses a different one later ("fingerprint mismatch"),
 * so it must stay stable across restarts AND ideally re-installs: the default material is hostname + CPU model +
 * device model, the app should pass a stable per-install seed (e.g. derived from ANDROID_ID) for stronger identity.
 */
object Fingerprint {
    const val FILE_NAME = "fingerprint"

    fun compute(material: String): String {
        val sum = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(48)
        for (i in 0 until 24) sb.append(String.format("%02x", sum[i].toInt() and 0xff))
        return sb.toString()
    }

    /** Reads the persisted fingerprint, or generates (and persists, best effort) a new one. */
    fun loadOrCreate(dataDir: File?, info: DeviceInfo, seed: String?): String {
        if (dataDir != null) {
            val f = File(dataDir, FILE_NAME)
            val existing = try { if (f.isFile) f.readText().trim() else "" } catch (e: Exception) { "" }
            if (existing.isNotEmpty()) return existing
        }
        val material = if (!seed.isNullOrEmpty()) "seed:$seed" else info.hostname + info.cpuModel + info.deviceModel
        val fp = compute(material)
        if (dataDir != null) {
            try { dataDir.mkdirs(); File(dataDir, FILE_NAME).writeText(fp) } catch (e: Exception) { /* not fatal, regenerated identically */ }
        }
        return fp
    }
}
