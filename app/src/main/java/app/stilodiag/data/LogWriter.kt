package app.stilodiag.data

import app.stilodiag.obd.Sensor
import java.io.BufferedWriter
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * One row per reading, because the adapter reads values one after another and the exact
 * time of each matters. Header lines start with '#'.
 */
class LogWriter(val file: File, header: List<Pair<String, String>>) {
    private val out: BufferedWriter = file.bufferedWriter()
    private val t0 = System.nanoTime()
    private var lastFlush = 0L
    private var open = true
    var rows = 0
        private set

    init {
        header.forEach { (k, v) -> out.write("# $k: ${v.replace('\n', ' ').replace('\r', ' ')}\n") }
        out.write("time,elapsed_ms,kind,pid,name,value,unit,raw\n")
        out.flush()
    }

    @Synchronized
    fun sample(s: Sensor, value: Double, raw: String) =
        row("data", s.key, s.name, "%.3f".format(Locale.ROOT, value), s.unit, raw)

    /** Asked, but no usable answer; [raw] is what came instead. */
    @Synchronized
    fun miss(s: Sensor, raw: String) = row("miss", s.key, s.name, "", s.unit, raw)

    /** Events are flushed at once, so they survive if the phone kills the app. */
    @Synchronized
    fun event(text: String) {
        row("event", "", text, "", "", "")
        if (open) out.flush()
    }

    private fun row(vararg fields: String) {
        if (!open) return
        val ms = (System.nanoTime() - t0) / 1_000_000
        out.write("${LocalDateTime.now().format(stamp)},$ms,${fields.joinToString(",") { quote(it) }}\n")
        rows++
        if (ms - lastFlush > 1000) {
            out.flush()
            lastFlush = ms
        }
    }

    private fun quote(s: String) =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${s.replace("\"", "\"\"")}\"" else s

    @Synchronized
    fun close() {
        if (!open) return
        open = false
        out.close()
    }

    private companion object {
        val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS")
    }
}
