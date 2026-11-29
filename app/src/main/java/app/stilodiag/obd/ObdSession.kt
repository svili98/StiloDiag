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

/** The app itself refused to do something; the link is fine. */
class RefusedException(message: String) : Exception(message)

sealed interface ClearResult {
    data class Done(val after: Codes) : ClearResult
    data class Refused(val reason: String) : ClearResult

    /** Nothing was sent: the user has to confirm this situation first. */
    data class NeedsConfirm(val situation: String) : ClearResult
}

class ObdSession private constructor(
    val elm: Elm,
    val adapter: String,
    val voltage: String,
    val protocol: String,
    val isCan: Boolean,
    val headerSample: String,
    val supported: Set<Int>,
    /** Everything this car really offers, plus the adapter voltage. */
    val sensors: List<Sensor>,
    /** "1" when the adapter answers sooner if told to expect one reply, see [measureSuffix]. */
    private val suffix: String,
    /** Address of the engine ECU, as seen in its answers. */
    private val ecuAddress: Int,
) {
    /** Commanded boost and solenoid duty come from the manufacturer's own blocks. */
    val fiatBlocks: Boolean get() = sensors.any { it.pid >= Sensors.BLOCK }

    /** The protocol that works with this car, as the ELM327 digit. */
    val protocolDigit: Char get() = protocol.substringAfterLast('[').dropLast(1).last()

    val quickReplies get() = suffix.isNotEmpty()

    suspend fun read(s: Sensor): Reading = read(s.pid, listOf(s)).single().second

    /** All [wanted] sensors must belong to [pid]; they are read with one request. */
    suspend fun read(pid: Int, wanted: List<Sensor>): List<Pair<Sensor, Reading>> {
        if (pid == Sensors.adapterVoltage.pid) {
            val r = elm.send("ATRV", 2000)
            return wanted.map { it to Reading(parseVolts(r.oneLine), r.explain()) }
        }
        if (pid >= Sensors.BLOCK) {
            val r = elm.readBlock(ecuAddress, pid and 0xFF)
            val d = r.data(0x61, pid and 0xFF) ?: return wanted.map { it to Reading(null, r.explain()) }
            val raw = hex(d)
            return wanted.map { it to Reading(it.value(d), raw) }
        }
        // Long answers may come in several messages, so the count is only given for short ones.
        val short = wanted.all { it.bytes in 1..4 && it.maskBit < 0 }
        val r = elm.send("01%02X".format(pid) + if (short) suffix else "", 2500)
        val d = r.data(0x41, pid) ?: return wanted.map { it to Reading(null, r.explain()) }
        val raw = d.joinToString("") { "%02X".format(it) }
        return wanted.map { it to Reading(it.value(d), raw) }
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

    /** Why clearing needs an extra yes from the user; null when the engine is known to be off. */
    suspend fun clearSituation(): String? {
        val rpm = if (0x0C in supported) read(Sensors.of(0x0C)!!).value else null
        val speed = if (0x0D in supported) read(Sensors.of(0x0D)!!).value else null
        return when {
            speed != null && speed > 0 -> "Auto se kreće (${speed.toInt()} km/h)."
            rpm == null -> "ECU ne javlja obrtaje, pa se ne zna da li motor radi."
            rpm > 0 -> "Motor radi (${rpm.toInt()} o/min)."
            else -> null
        }
    }

    /** Without [confirmed], only with the engine known to be off. The ECU may still refuse with it running. */
    suspend fun clearCodes(settleMs: Long = 1500, confirmed: Boolean = false): ClearResult {
        if (!confirmed) clearSituation()?.let { return ClearResult.NeedsConfirm(it) }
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
        appendLine("Zadati/stvarni pritisak turbine: ${if (fiatBlocks) "dostupno (Fiat)" else if (sensors.any { it.key == "70.z" }) "dostupno" else "ECU ih ne daje preko standardnog OBD-a"}")
        appendLine("Položaj aktuatora turbine: ${if (sensors.any { it.key == "71.s" }) "dostupno" else "ECU ga ne daje preko standardnog OBD-a"}")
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
            val text = calibration(cal)
            appendLine("Oznaka softvera (CALID): ${text.ifEmpty { "ECU je ne daje (${cal.oneLine})" }}")
            progress("Merim brzinu…")
            val fast = listOf(0x0C, 0x0B, 0x04, 0x10).filter { it in supported }
            if (fast.isNotEmpty()) {
                var good = 0
                val t0 = System.nanoTime()
                repeat(8) { fast.forEach { p -> if (elm.send("01%02X".format(p), 2500).data(0x41, p) != null) good++ } }
                val s = (System.nanoTime() - t0) / 1e9
                appendLine("Skraćeno čekanje odgovora: ${if (quickReplies) "da" else "ne"}")
            appendLine("Brzina: %.1f PID/s (%d od %d uspešno)".format(java.util.Locale.ROOT, good / s, good, fast.size * 8))
            }
        }
        appendLine()
        appendLine("===== Sirova komunikacija =====")
        elm.transcript().forEach { appendLine(it) }
    }

    /**
     * Asks the engine ECU for every KWP2000 manufacturer block (service 21) and reads the ones that
     * exist a few times, next to RPM and MAP, so their meaning can be worked out later. Reads only:
     * no diagnostic session is opened, nothing is written or actuated.
     */
    suspend fun scanManufacturer(title: String, progress: (String) -> Unit = {}): String {
        if (isCan) return "$title\nECU je na CAN mreži; ovo ispitivanje je za K-liniju (KWP2000).\n"
        val speed = if (0x0D in supported) read(Sensors.of(0x0D)!!).value else null
        if (speed == null) throw RefusedException("ECU ne javlja brzinu, pa ne znam da li auto stoji. Ispitivanje nije pokrenuto.")
        if (speed > 0) throw RefusedException("Auto se kreće. Ispitivanje se radi samo u mestu.")
        val address = ecuAddress
        val original = protocolDigit
        suspend fun enter() {
            if (original != '4' && original != '5') elm.send("ATSP5")
            elm.send("ATAL")
            elm.setPhysicalAddress(address)
        }

        /** Null means standing still; otherwise why the scan must stop. */
        suspend fun mustStop(): String? {
            elm.setObdAddress()
            var v = elm.send("010D", 2500).data(0x41, 0x0D)
            if (v == null) { // not understood this way: go back to plain OBD to ask
                restore(original)
                v = elm.send("010D", 2500).data(0x41, 0x0D)
                if (v != null) enter()
            } else elm.setPhysicalAddress(address)
            return when {
                v == null -> "ECU više ne javlja brzinu"
                v[0] > 0 -> "auto se pokrenuo"
                else -> null
            }
        }
        val text = StringBuilder("$title\nVreme: ${LocalDateTime.now().format(stamp)}\nAdapter: $adapter\nProtokol: $protocol\nSa zaglavljem: $headerSample\n")
        text.appendLine("Adresa ECU-a: %02X".format(address))
        var broken: IOException? = null
        try {
            enter()
            var stop: String? = null
            val found = mutableListOf<Int>()
            val refused = sortedMapOf<String, Int>()
            var silent = 0
            for (id in 0..0xFF) {
                if (id > 0 && id % 16 == 0) stop = mustStop()
                if (stop != null) break
                progress("Fiat podaci: blok %02X od FF, nađeno ${found.size}".format(id))
                val r = elm.readLocalId(id)
                if (r.timedOut) text.appendLine("21%02X: nepotpun odgovor: %s".format(id, r.oneLine))
                val d = if (r.timedOut) null else r.data(0x61, id)
                val no = r.messages.firstOrNull { it.size >= 3 && it[0] == 0x7F && it[1] == 0x21 }
                when {
                    d != null -> {
                        found += id
                        text.appendLine("21%02X (${d.size} B): %s".format(id, hex(d)))
                    }
                    no != null -> "%02X".format(no[2]).let { refused[it] = (refused[it] ?: 0) + 1 }
                    else -> silent++
                }
                // An ECU that speaks this at all at least says no.
                if (id == 15 && found.isEmpty() && refused.isEmpty()) {
                    text.appendLine("Posle 16 blokova ECU nije ništa odgovorio (${r.oneLine}), ispitivanje prekinuto.")
                    break
                }
            }
            text.appendLine("Nađeno blokova: ${found.size}; odbijeno: $refused; bez odgovora: $silent")
            if (found.isNotEmpty()) for (n in 0 until 5) {
                if (stop == null) stop = mustStop()
                if (stop != null) break
                text.appendLine().appendLine("--- krug ${n + 1}, ${LocalDateTime.now().format(stamp)}")
                for (pid in listOf("010C", "010B", "0104", "0149")) {
                    val r = elm.send(pid, 2500)
                    text.appendLine("$pid: ${r.oneLine}")
                }
                for (id in found) {
                    progress("Fiat podaci: krug ${n + 1} od 5, blok %02X".format(id))
                    val r = elm.readLocalId(id)
                    val d = if (r.timedOut) null else r.data(0x61, id)
                    text.appendLine("21%02X: %s".format(id, d?.let(::hex) ?: "bez odgovora"))
                }
            }
            if (stop != null) text.appendLine("PREKINUTO: $stop.")
        } catch (e: IOException) {
            broken = e // what was read so far is still worth keeping
            text.appendLine("PREKINUTO: ${e.message}")
        }
        if (broken == null) {
            progress("Vraćam adapter na OBD…")
            restore(original)
        }
        text.appendLine().appendLine("===== Sirova komunikacija =====")
        elm.transcript().forEach { text.appendLine(it) }
        return Elm.maskVin(text.toString())
    }

    private fun hex(d: IntArray) = d.joinToString("") { "%02X".format(it) }

    /** Full reset, as single settings cannot all be taken back one by one on every clone. */
    private suspend fun restore(protocolDigit: Char) {
        elm.send("ATPC")
        elm.send("ATZ", 4000)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) elm.send(c)
        if (fiatBlocks) elm.send("ATAL")
        startEcu(elm, protocolDigit)
    }

    companion object {
        private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun show(list: List<String>?) = when {
            list == null -> "ECU nije odgovorio"
            list.isEmpty() -> "nema"
            else -> list.joinToString(", ")
        }

        fun parseVolts(s: String): Double? = Regex("""(\d{1,2}\.\d)\d?\s*V""").find(s)?.groupValues?.get(1)?.toDoubleOrNull()

        /** K-line before the adapter's own search, which also tries CAN: a wrong guess there could disturb other modules. */
        const val SEARCH_ALL = "5430"
        const val K_LINE = "543"

        /** [protocols]: ELM327 protocol digits to try, in order. While driving this must be just the known one. */
        suspend fun open(
            elm: Elm,
            protocols: String = SEARCH_ALL,
            /** Read manufacturer blocks, if the ECU is one whose blocks are known. */
            useFiatBlocks: Boolean = true,
            onProtocol: (Char) -> Unit = {},
            progress: (String) -> Unit = {},
        ): ObdSession {
            progress("Podešavam adapter…")
            elm.send("ATPC") // a connection that was cut may have left its session with the ECU open
            elm.send("ATZ", 4000)
            for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) elm.send(c)
            val id = elm.send("ATI")
            val volts = elm.send("ATRV")
            if (id.oneLine.isBlank() && volts.oneLine.isBlank())
                throw IOException("Povezano, ali ne odgovara kao ELM327. Proveri IP i port.")

            var last = ""
            var ok = false
            var answering = 0
            for (p in protocols) {
                progress(if (p == '0') "Tražim ECU…" else "Tražim ECU (protokol $p)…")
                val r = startEcu(elm, p, retry = p == protocols.first()) { progress("ECU još drži staru vezu, čekam…") }
                last = r.oneLine
                if ((r.data(0x41, 0x00)?.size ?: 0) >= 4) {
                    ok = true
                    answering = r.messages.count { it.size > 1 && it[0] == 0x41 && it[1] == 0x00 }
                    break
                }
            }
            if (!ok) throw IOException("ECU ne odgovara ($last). Da li je kontakt uključen?")

            val dp = elm.send("ATDP").oneLine
            val dpn = elm.send("ATDPN").oneLine
            dpn.lastOrNull()?.let(onProtocol) // remembered at once, in case the link breaks below
            val isCan = dpn.lastOrNull()?.let { it in "6789ABC" } ?: false
            elm.send("ATH1")
            val header = elm.send("0100").oneLine
            elm.send("ATH0")
            progress("Čitam listu podataka…")
            val supported = readSupported(elm, "01", "")
            val samples = supported.filter(Sensors::needsSample)
                .mapNotNull { pid -> elm.send("01%02X".format(pid)).data(0x41, pid)?.let { pid to it } }.toMap()
            val address = header.replace(" ", "").drop(4).take(2).toIntOrNull(16) ?: 0x10
            val fiat = useFiatBlocks && (dpn.lastOrNull() ?: ' ') in "45" && hasKnownBlocks(elm, address, supported, progress)
            val sensors = Sensors.available(supported, samples, parseVolts(volts.oneLine) != null, fiat)
            val suffix = if (answering == 1 && 0x0C in supported) measureSuffix(elm) else ""
            return ObdSession(elm, id.oneLine, volts.oneLine, "$dp [$dpn]", isCan, header, supported, sensors, suffix, address)
        }

        /**
         * Straight after another session the ECU refuses to start a new one until the old one times out (5 s).
         * Seen on the real car: BUS INIT: ERROR, then fine a few seconds later.
         */
        private suspend fun startEcu(elm: Elm, protocol: Char, retry: Boolean = true, waiting: () -> Unit = {}): ElmReply {
            elm.send("ATSP$protocol")
            val r = elm.send("0100", 20000)
            if (!retry || protocol == '0' || "BUS INIT" !in r.oneLine || r.messages.isNotEmpty()) return r
            waiting()
            elm.send("ATPC")
            kotlinx.coroutines.delay(sessionTimeoutMs)
            return elm.send("0100", 20000)
        }

        /** Shortened by tests. */
        internal var sessionTimeoutMs = 5500L

        private fun calibration(r: ElmReply) = r.messages.filter { it.size > 3 && it[0] == 0x49 && it[1] == 0x04 }
            .flatMap { it.drop(3) }.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("")

        /** Manufacturer blocks are only read on an ECU software whose blocks are known, and only if they make sense. */
        private suspend fun hasKnownBlocks(elm: Elm, address: Int, supported: Set<Int>, progress: (String) -> Unit): Boolean {
            if (0x0B !in supported || 0x05 !in supported) return false
            progress("Prepoznajem ECU…")
            val software = calibration(elm.send("0904", 8000))
            if (Sensors.fiatSoftware.none { software.startsWith(it) }) return false
            elm.send("ATAL")
            val map = elm.send("010B").data(0x41, 0x0B) ?: return false
            val coolant = elm.send("0105").data(0x41, 0x05) ?: return false
            val a1 = elm.readBlock(address, 0xA1).takeIf { !it.timedOut }?.data(0x61, 0xA1) ?: return false
            return Sensors.fiatBlockFits(a1, map[0].toDouble(), coolant[0] - 40.0)
        }

        /**
         * "010C1" tells the adapter to stop waiting after one reply, which can double the speed.
         * Some clones do not know it, so it is used only if it works every time and is really faster.
         */
        private suspend fun measureSuffix(elm: Elm): String {
            elm.send("010C") // settles the adaptive timing first
            var plain = 0L
            var quick = 0L
            repeat(4) {
                val a = elm.send("010C", 2500)
                val b = elm.send("010C1", 2500)
                if (a.data(0x41, 0x0C) == null || b.data(0x41, 0x0C) == null) return ""
                plain += a.elapsedMs
                quick += b.elapsedMs
            }
            return if (quick * 10 < plain * 9) "1" else ""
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
