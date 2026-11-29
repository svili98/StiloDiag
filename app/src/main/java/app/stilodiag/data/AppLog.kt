package app.stilodiag.data

import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The app's own diary, written even when nothing is connected. Bounded to two files.
 * Never throws: failing to log must not break what is being logged.
 */
class AppLog(private val dir: File, private val maxBytes: Long = 2_000_000) {
    private val current = File(dir, "dnevnik.txt")
    private val previous = File(dir, "dnevnik-stari.txt")

    @Synchronized
    fun line(text: String) {
        try {
            dir.mkdirs()
            if (current.length() > maxBytes) {
                previous.delete()
                current.renameTo(previous)
            }
            current.appendText("${LocalDateTime.now().format(stamp)}  $text\n")
        } catch (_: IOException) {
        }
    }

    /** Broken links are everyday events and get one line; anything else gets its full trace. */
    fun error(what: String, e: Throwable) =
        line("GREŠKA $what" + if (e is IOException) ": ${e.javaClass.simpleName}: ${e.message}" else "\n${e.stackTraceToString().trim()}")

    /** Older part first. Throws if the target cannot be written. */
    @Synchronized
    fun exportTo(target: File) {
        target.outputStream().use { out ->
            for (f in listOf(previous, current)) if (f.exists()) f.inputStream().use { it.copyTo(out) }
        }
    }

    private companion object {
        val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    }
}
