package dev.beszel.agent.collect

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.beszel.core.DeviceInfo

/** Static facts about the device, captured from [Build]/system properties. Injectable for tests. */
data class BuildFacts(
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val release: String = Build.VERSION.RELEASE ?: "",
    val manufacturer: String = Build.MANUFACTURER ?: "",
    val model: String = Build.MODEL ?: "",
    val hardware: String = Build.HARDWARE ?: "",
    val supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
    val socManufacturer: String? = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null,
    val socModel: String? = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
    val kernel: String = System.getProperty("os.version") ?: "",
)

internal object CpuInfoParser {
    /** `Hardware` / `model name` / `Processor` from /proc/cpuinfo (first usable wins in that order). */
    fun parseModel(text: String): String? {
        val wanted = listOf("hardware", "model name", "processor")
        val found = HashMap<String, String>()
        for (line in text.lineSequence()) {
            val i = line.indexOf(':')
            if (i <= 0) continue
            val k = line.substring(0, i).trim().lowercase()
            val v = line.substring(i + 1).trim()
            // On arm64 "processor" is the core index ("0"); only accept descriptive text.
            if (k in wanted && v.isNotEmpty() && !v.all { it.isDigit() } && k !in found) found[k] = v
        }
        return wanted.firstNotNullOfOrNull { found[it] }
    }
}

internal object CpuRangeParser {
    /** "0-7" / "0-3,6-7" / "0" -> count of CPUs. */
    fun count(text: String): Int? {
        var n = 0
        for (part in text.trim().split(',')) {
            val p = part.trim().split('-')
            when (p.size) {
                1 -> { p[0].toIntOrNull() ?: return null; n += 1 }
                2 -> {
                    val a = p[0].toIntOrNull() ?: return null
                    val b = p[1].toIntOrNull() ?: return null
                    if (b < a || b > 4096) return null
                    n += b - a + 1
                }
                else -> return null
            }
        }
        return n.takeIf { it > 0 }
    }
}

class DeviceInfoCollector(
    private val context: Context?,
    private val files: SafeFiles,
    private val memory: MemoryCollector,
    private val facts: BuildFacts = BuildFacts(),
    private val availableProcessors: () -> Int = { Runtime.getRuntime().availableProcessors() },
) {
    fun collect(): DeviceInfo {
        val threads = threadCount()
        return DeviceInfo(
            hostname = hostname(),
            osName = "Android ${facts.release.ifBlank { "?" }} (API ${facts.sdkInt})",
            kernel = facts.kernel.trim(),
            arch = arch(),
            cpuModel = cpuModel(),
            // Phone SoCs have no SMT, so physical cores == logical CPUs (we do not read topology/, it adds nothing).
            cores = threads,
            threads = threads,
            memoryTotalBytes = memory.totalBytes(),
            deviceModel = deviceModel(),
        )
    }

    internal fun hostname(): String {
        val name = guarded {
            context?.contentResolver?.let { Settings.Global.getString(it, Settings.Global.DEVICE_NAME) }
        }
        return sanitizeHostname(name).ifEmpty { sanitizeHostname(facts.model) }.ifEmpty { "android" }
    }

    internal fun arch(): String {
        val abi = facts.supportedAbis.firstOrNull() ?: return System.getProperty("os.arch") ?: ""
        return when {
            abi.startsWith("arm64") -> "arm64"
            abi.startsWith("armeabi") -> "arm"
            abi == "x86_64" -> "amd64"
            abi == "x86" -> "386"
            abi.startsWith("riscv64") -> "riscv64"
            else -> abi
        }
    }

    internal fun cpuModel(): String {
        val socModel = facts.socModel?.trim().orEmpty()
        if (socModel.isNotEmpty() && !socModel.equals(Build.UNKNOWN, true)) {
            val maker = facts.socManufacturer?.trim().orEmpty()
            return if (maker.isNotEmpty() && !maker.equals(Build.UNKNOWN, true) && !socModel.startsWith(maker, true)) "$maker $socModel" else socModel
        }
        files.readText(files.proc("cpuinfo"), 256 * 1024)?.let { CpuInfoParser.parseModel(it) }?.let { return it }
        return facts.hardware.ifBlank { facts.model }
    }

    internal fun threadCount(): Int {
        files.readLine(files.sys("devices/system/cpu/present"))?.let { CpuRangeParser.count(it) }?.let { return it }
        return availableProcessors().coerceAtLeast(1)
    }

    internal fun deviceModel(): String {
        val m = facts.manufacturer.trim()
        val model = facts.model.trim()
        return when {
            model.isEmpty() -> m
            m.isEmpty() || model.startsWith(m, ignoreCase = true) -> model
            else -> "${m.replaceFirstChar { it.uppercase() }} $model"
        }
    }

    companion object {
        /** Hostname-ish: [A-Za-z0-9._-], whitespace/other runs collapsed to '-', max 63 chars, no leading/trailing '-' . */
        fun sanitizeHostname(raw: String?): String {
            if (raw == null) return ""
            val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.')
            return cleaned.take(63).trim('-', '.')
        }
    }
}
