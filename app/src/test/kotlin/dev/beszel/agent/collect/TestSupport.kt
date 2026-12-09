package dev.beszel.agent.collect

import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

/** Deterministic clock; `onSleep` lets a test mutate fixture files "while the collector sleeps". */
class FakeClock(
    var wall: Long = 1_733_700_000_000L,
    var elapsed: Long = 3_600_000L,
    var onSleep: (Long) -> Unit = {},
) : CollectorClock {
    var sleptMs = 0L
    override fun wallMs() = wall
    override fun elapsedRealtimeMs() = elapsed
    override fun sleep(ms: Long) {
        sleptMs += ms
        elapsed += ms
        wall += ms
        onSleep(ms)
    }
}

/** Simulates SELinux: opening any file under a denied prefix fails like an app hitting EACCES. */
class DenyingReader(private val denied: List<File>, private val how: Mode = Mode.SECURITY) : TextReader {
    enum class Mode { SECURITY, EACCES_IO, NOT_FOUND }

    override fun read(file: File, maxBytes: Int): String {
        if (denied.any { file.path.startsWith(it.path) }) {
            when (how) {
                Mode.SECURITY -> throw SecurityException("EACCES (Permission denied): ${file.path}")
                Mode.EACCES_IO -> throw java.io.IOException("open failed: EACCES (Permission denied)")
                Mode.NOT_FOUND -> throw FileNotFoundException("${file.path} (Permission denied)")
            }
        }
        return TextReader.Default.read(file, maxBytes)
    }
}

/** A throw-everything reader: every file access blows up with an arbitrary exception. */
val ExplodingReader = TextReader { _, _ -> throw IllegalStateException("boom") }

object Fixtures {
    /** Copies the classpath fixture tree `collect/<scenario>` into a fresh temp dir and returns it (contains proc/ and sys/). */
    fun scenario(name: String): File {
        val src = File(requireNotNull(Fixtures::class.java.classLoader.getResource("collect/$name")) { "missing fixture $name" }.toURI())
        val dst = Files.createTempDirectory("fixture-$name").toFile()
        dst.deleteOnExit()
        src.copyRecursively(dst, overwrite = true)
        return dst
    }

    fun emptyTree(): File = Files.createTempDirectory("fixture-blank").toFile().also { it.deleteOnExit() }

    fun files(tree: File, reader: TextReader = TextReader.Default) =
        SafeFiles(File(tree, "proc").path, File(tree, "sys").path, reader)

    fun write(tree: File, relative: String, text: String) {
        val f = File(tree, relative)
        f.parentFile.mkdirs()
        f.writeText(text)
    }

    /** /proc/stat text for [n] cores where each core row is (user, nice, system, idle, iowait, irq, softirq, steal). */
    fun stat(vararg rows: LongArray): String {
        val tot = LongArray(8) { i -> rows.sumOf { it[i] } }
        val sb = StringBuilder("cpu  ${tot.joinToString(" ")} 0 0\n")
        rows.forEachIndexed { i, r -> sb.append("cpu$i ${r.joinToString(" ")} 0 0\n") }
        sb.append("intr 1 2 3\nctxt 4\nbtime 5\n")
        return sb.toString()
    }

    fun row(busy: Long, idle: Long) = longArrayOf(busy, 0, 0, idle, 0, 0, 0, 0)
}
