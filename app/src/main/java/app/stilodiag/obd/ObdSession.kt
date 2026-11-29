package app.stilodiag.obd

import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Null list = the ECU did not answer, which is not the same as "no codes". */
data class Codes(
    val stored: List<String>?,
    val pending: List<String>?,
    val readAt: LocalDateTime = LocalDateTime.now(),
)

data class FreezeFrame(val code: String?, val values: List<Pair<String, String>>, val note: String? = null)

/** [value] is null when there was no usable answer; [raw] then says what came instead. */
class Reading(val value: Double?, val raw: String)

sealed interface ClearResult {
    data class Done(val after: Codes) : ClearResult
    data class Refused(val reason: String) : ClearResult
}

class ObdSession private constructor(
    val elm: Elm,
    val adapter: String,
    val voltage: String,
    val protocol: String,
    val isCan: Boolean,
    val headerSample: String,
    val supported: Set<Int>,
) {
    /** Sensors this car really offers, plus the adapter voltage. */
    val sensors: List<Sensor> =
        Sensors.all.filter { it.pid in supported } +
            (if (parseVolts(voltage) != null) listOf(Sensors.adapterVoltage) else emptyList())

    suspend fun read(s: Sensor): Reading {
        if (s.pid < 0) {
            val r = elm.send("ATRV", 2000)
            return Reading(parseVolts(r.oneLine), r.explain())
        }
        val r = elm.send("01%02X".format(s.pid), 2500)
        val d = r.data(0x41, s.pid)
        if (d == null || d.size < s.bytes) return Reading(null, r.explain())
        return Reading(s.decode(d), d.joinToString("") { "%02X".format(it) })
    }

    private fun ElmReply.explain() =
        listOf(oneLine, if (timedOut) "TIMEOUT" else "").filter { it.isNotEmpty() }.joinToString(" ")

    suspend fun readCodes() = Codes(readCodeList("03", 0x43), readCodeList("07", 0x47))

    private suspend fun readCodeList(cmd: String, service: Int): List<String>? {
        val r = elm.send(cmd)
        val answers = r.messages.filter { it.isNotEmpty() && it[0] == service }
        if (answers.isEmpty()) return null
        return answers.flatMap { Dtc.decodeList(it.copyOfRange(1, it.size), isCan) }.distinct()
    }

    suspend fun readFreezeFrame(): FreezeFrame {
        val r = elm.send("020200")
        val d = r.data(0x42, 0x02, 0x00)
        if (d == null || d.size < 2) return FreezeFrame(null, emptyList(), "ECU ga ne daje (${r.oneLine})")
        if (d[0] == 0 && d[1] == 0) return FreezeFrame(null, emptyList(), "nije sačuvan")
        val values = readSupported(elm, "02", "00").filter { it != 0x02 }.map { pid ->
            val rr = elm.send("02%02X00".format(pid))
            val v = rr.data(0x42, pid, 0x00)
            Sensors.name(pid) to (v?.let { Sensors.describe(pid, it) } ?: "bez odgovora (${rr.oneLine})")
        }
        return FreezeFrame(Dtc.decode(d[0], d[1]), values)
    }

    /** Refuses with the engine running: many ECUs reject it and the result is ambiguous. */
    suspend fun clearCodes(settleMs: Long = 1500): ClearResult {
        Sensors.of(0x0C)?.takeIf { 0x0C in supported }?.let { rpm ->
            val v = read(rpm)
            if (v.value != null && v.value > 0) return ClearResult.Refused("Motor radi. Ugasi motor, ostavi kontakt uključen.")
        }
        val r = elm.sendClearCodes()
        if (r.messages.none { it.isNotEmpty() && it[0] == 0x44 })
            return ClearResult.Refused("ECU nije potvrdio brisanje (${r.oneLine.ifEmpty { "bez odgovora" }}).")
        kotlinx.coroutines.delay(settleMs)
        return ClearResult.Done(readCodes())
    }

    /** Everything needed to judge what this ECU supports. The VIN is deliberately not read. */
    suspend fun buildReport(title: String, full: Boolean = true, progress: (String) -> Unit = {}): String = buildString {
        appendLine(title)
        appendLine("Vreme: ${LocalDateTime.now().format(stamp)}")
        appendLine("Adapter: $adapter")
        appendLine("Napon adaptera pri povezivanju: $voltage")
        appendLine("Protokol: $protocol")
        appendLine("Sa zaglavljem: $headerSample")
        appendLine()
        progress("Čitam greške…")
        val codes = readCodes()
        appendLine("Sačuvane greške: ${show(codes.stored)}")
        appendLine("Pending greške:  ${show(codes.pending)}")
        val ff = readFreezeFrame()
        appendLine("Freeze frame:    ${ff.code ?: ff.note}")
        ff.values.forEach { appendLine("  ${it.first}: ${it.second}") }
        appendLine()
        appendLine("Podržani PID-ovi (${supported.size}):")
        for (pid in supported.sorted()) {
            progress("Čitam PID %02X…".format(pid))
            val r = elm.send("01%02X".format(pid))
            val d = r.data(0x41, pid)
            appendLine("  %02X  %s: %s".format(pid, Sensors.name(pid), d?.let { Sensors.describe(pid, it) } ?: "bez odgovora (${r.oneLine})"))
        }
        appendLine()
        if (full) {
            progress("Čitam oznaku softvera…")
            val cal = elm.send("0904", 8000)
            val text = cal.messages.filter { it.size > 3 && it[0] == 0x49 && it[1] == 0x04 }
                .flatMap { it.drop(3) }.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("")
            appendLine("Oznaka softvera (CALID): ${text.ifEmpty { "ECU je ne daje (${cal.oneLine})" }}")
            progress("Merim brzinu…")
            val fast = listOf(0x0C, 0x0B, 0x04, 0x10).filter { it in supported }
            if (fast.isNotEmpty()) {
                var good = 0
                val t0 = System.nanoTime()
                repeat(8) { fast.forEach { p -> if (elm.send("01%02X".format(p), 2500).data(0x41, p) != null) good++ } }
                val s = (System.nanoTime() - t0) / 1e9
                appendLine("Brzina: %.1f PID/s (%d od %d uspešno)".format(java.util.Locale.ROOT, good / s, good, fast.size * 8))
            }
        }
        appendLine()
        appendLine("===== Sirova komunikacija =====")
        elm.transcript().forEach { appendLine(it) }
    }

    companion object {
        private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun show(list: List<String>?) = when {
            list == null -> "ECU nije odgovorio"
            list.isEmpty() -> "nema"
            else -> list.joinToString(", ")
        }

        fun parseVolts(s: String): Double? = Regex("""(\d{1,2}\.\d)\d?\s*V""").find(s)?.groupValues?.get(1)?.toDoubleOrNull()

        suspend fun open(elm: Elm, progress: (String) -> Unit = {}): ObdSession {
            progress("Podešavam adapter…")
            elm.send("ATZ", 4000)
            for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) elm.send(c)
            val id = elm.send("ATI")
            val volts = elm.send("ATRV")
            if (id.oneLine.isBlank() && volts.oneLine.isBlank())
                throw IOException("Povezano, ali ne odgovara kao ELM327. Proveri IP i port.")

            // Automatic first, then the likely protocols by hand, as clones often fail at auto.
            var last = ""
            var ok = false
            for (p in "054361") {
                progress(if (p == '0') "Tražim ECU…" else "Tražim ECU (protokol $p)…")
                elm.send("ATSP$p")
                val r = elm.send("0100", 20000)
                last = r.oneLine
                if ((r.data(0x41, 0x00)?.size ?: 0) >= 4) {
                    ok = true
                    break
                }
            }
            if (!ok) throw IOException("ECU ne odgovara ($last). Da li je kontakt uključen?")

            val dp = elm.send("ATDP").oneLine
            val dpn = elm.send("ATDPN").oneLine
            val isCan = dpn.lastOrNull()?.let { it in "6789ABC" } ?: false
            elm.send("ATH1")
            val header = elm.send("0100").oneLine
            elm.send("ATH0")
            progress("Čitam listu podataka…")
            val supported = readSupported(elm, "01", "")
            return ObdSession(elm, id.oneLine, volts.oneLine, "$dp [$dpn]", isCan, header, supported)
        }

        private suspend fun readSupported(elm: Elm, mode: String, frame: String): Set<Int> {
            val service = 0x40 + mode.toInt(16)
            val skip = 2 + frame.length / 2
            val all = sortedSetOf<Int>()
            for (base in 0..0xE0 step 0x20) {
                val found = elm.send("$mode%02X$frame".format(base)).messages
                    .filter { it.size >= skip + 4 && it[0] == service && it[1] == base }
                    .flatMap { Sensors.decodeBitmap(base, it.copyOfRange(skip, skip + 4)) }.toSet()
                all += found
                if (base + 0x20 !in found) break
            }
            return all.filter { it % 0x20 != 0 }.toSortedSet()
        }
    }
}
