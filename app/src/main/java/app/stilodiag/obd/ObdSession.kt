package app.stilodiag.obd

import app.stilodiag.tr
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

/** What was learned about a vehicle the first time, so it need not be read again at every connection. */
class Known(
    val protocolName: String,
    val header: String,
    val adapter: String,
    val supported: Set<Int>,
    /** First answers of PIDs that say themselves which of their values exist. */
    val samples: Map<Int, IntArray>,
    /** Whether the manufacturer blocks are there; null when that was not tried. */
    val blocks: Boolean?,
    val suffix: String,
    val calibration: String,
)

/** The connected car does not look like the one remembered. */
class VehicleMismatchException(message: String) : Exception(message)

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
    val known: Known,
    /** True when [known] was used instead of reading it all again. */
    val fromMemory: Boolean,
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
            val d = (if (r.timedOut) null else r.data(0x61, pid and 0xFF)) ?: return wanted.map { it to Reading(null, r.explain()) }
            val raw = hex(d)
            return wanted.map { it to Reading(it.value(d), raw) }
        }
        // Long answers may come in several messages, so the count is only given for short ones.
        val short = wanted.all { it.bytes in 1..4 && it.maskBit < 0 }
        val r = elm.send("01%02X".format(pid) + if (short) suffix else "", 2500)
        val d = (if (r.timedOut) null else r.data(0x41, pid)) ?: return wanted.map { it to Reading(null, r.explain()) }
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
        if (d == null || d.size < 2) return FreezeFrame(null, emptyList(), tr("ECU ga ne daje (%s)", r.oneLine))
        if (d[0] == 0 && d[1] == 0) return FreezeFrame(null, emptyList(), tr("nije sačuvan"))
        val values = readSupported(elm, "02", "00").filter { it != 0x02 }.map { pid ->
            val rr = elm.send("02%02X00".format(pid))
            val v = rr.data(0x42, pid, 0x00)
            Sensors.name(pid) to (v?.let { Sensors.describe(pid, it) } ?: tr("bez odgovora (%s)", rr.oneLine))
        }
        return FreezeFrame(Dtc.decode(d[0], d[1]), values)
    }

    /** Why clearing needs an extra yes from the user; null when the engine is known to be off. */
    suspend fun clearSituation(): String? {
        val rpm = if (0x0C in supported) read(Sensors.of(0x0C)!!).value else null
        val speed = if (0x0D in supported) read(Sensors.of(0x0D)!!).value else null
        return when {
            speed != null && speed > 0 -> tr("Auto se kreće (%s km/h).", speed.toInt())
            rpm == null -> tr("ECU ne javlja obrtaje, pa se ne zna da li motor radi.")
            rpm > 0 -> tr("Motor radi (%s o/min).", rpm.toInt())
            else -> null
        }
    }

    /** Without [confirmed], only with the engine known to be off. The ECU may still refuse with it running. */
    suspend fun clearCodes(settleMs: Long = 1500, confirmed: Boolean = false): ClearResult {
        if (!confirmed) clearSituation()?.let { return ClearResult.NeedsConfirm(it) }
        val r = elm.sendClearCodes()
        if (r.messages.none { it.isNotEmpty() && it[0] == 0x44 })
            return ClearResult.Refused(tr("ECU nije potvrdio brisanje (%s).", r.oneLine.ifEmpty { tr("bez odgovora") }))
        kotlinx.coroutines.delay(settleMs)
        return ClearResult.Done(readCodes())
    }

    /** Everything needed to judge what this ECU supports. The VIN is deliberately not read. */
    suspend fun buildReport(title: String, full: Boolean = true, progress: (String) -> Unit = {}): String = buildString {
        appendLine(title)
        appendLine(tr("Vreme: %s", LocalDateTime.now().format(stamp)))
        appendLine(tr("Adapter: %s", adapter))
        appendLine(tr("Napon adaptera pri povezivanju: %s", voltage))
        appendLine(tr("Protokol: %s", protocol))
        appendLine(tr("Sa zaglavljem: %s", headerSample))
        appendLine()
        progress(tr("Čitam greške…"))
        val codes = readCodes()
        appendLine(tr("Sačuvane greške: %s", show(codes.stored)))
        appendLine(tr("Pending greške:  %s", show(codes.pending)))
        val ff = readFreezeFrame()
        appendLine(tr("Freeze frame:    %s", ff.code ?: ff.note))
        ff.values.forEach { appendLine("  ${it.first}: ${it.second}") }
        appendLine()
        appendLine(tr("Zadati/stvarni pritisak turbine: %s", if (fiatBlocks || sensors.any { it.key == "70.z" }) tr("dostupno") else tr("ECU ih ne daje preko standardnog OBD-a")))
        appendLine(tr("Položaj aktuatora turbine: %s", if (sensors.any { it.key == "71.s" }) tr("dostupno") else tr("ECU ga ne daje preko standardnog OBD-a")))
        appendLine(tr("Podržani PID-ovi (%s):", supported.size))
        for (pid in supported.sorted()) {
            progress(tr("Čitam PID %02X…").format(pid))
            val r = elm.send("01%02X".format(pid))
            val d = r.data(0x41, pid)
            appendLine("  %02X  %s: %s".format(pid, Sensors.name(pid), d?.let { Sensors.describe(pid, it) } ?: tr("bez odgovora (%s)", r.oneLine)))
        }
        appendLine()
        if (full) {
            progress(tr("Čitam oznaku softvera…"))
            val cal = elm.send("0904", 8000)
            val text = calibration(cal)
            appendLine(tr("Oznaka softvera (CALID): %s", text.ifEmpty { tr("ECU je ne daje (%s)", cal.oneLine) }))
            progress(tr("Merim brzinu…"))
            val fast = listOf(0x0C, 0x0B, 0x04, 0x10).filter { it in supported }
            if (fast.isNotEmpty()) {
                var good = 0
                val t0 = System.nanoTime()
                repeat(8) { fast.forEach { p -> if (elm.send("01%02X".format(p), 2500).data(0x41, p) != null) good++ } }
                val s = (System.nanoTime() - t0) / 1e9
                appendLine(tr("Skraćeno čekanje odgovora: %s", if (quickReplies) tr("da") else tr("ne")))
                appendLine(tr("Brzina: %.1f PID/s (%d od %d uspešno)").format(java.util.Locale.ROOT, good / s, good, fast.size * 8))
            }
        }
        appendLine()
        appendLine(tr("===== Sirova komunikacija ====="))
        elm.transcript().forEach { appendLine(it) }
    }

    /**
     * Reads everything the ECU is willing to tell and returns it as text, for later study:
     * all of standard OBD, then the engine ECU's own KWP2000 identification, fault list and data blocks,
     * the latter several times next to RPM and MAP. Reads only: no diagnostic session is opened,
     * nothing is written, actuated or unlocked. The VIN is in the result.
     */
    suspend fun readEverything(
        title: String,
        /** Faults to ask the ECU about even if they are not stored now. */
        alsoFaults: Set<String> = emptySet(),
        /** Also try to read program memory, without unlocking anything; only with the engine off. */
        memory: Boolean = false,
        onVin: (String) -> Unit = {},
        progress: (String) -> Unit = {},
    ): String {
        val speed = if (0x0D in supported) read(Sensors.of(0x0D)!!).value else null
        if (speed == null) throw RefusedException(tr("ECU ne javlja brzinu, pa ne znam da li auto stoji. Čitanje nije pokrenuto."))
        if (speed > 0) throw RefusedException(tr("Auto se kreće. Ovo se radi samo u mestu."))
        val text = StringBuilder(tr("%s\nVreme: %s\nAdapter: %s\nNapon: %s\n", title, LocalDateTime.now().format(stamp), adapter, voltage))
        text.appendLine(tr("Protokol: %s\nSa zaglavljem: %s\nAdresa ECU-a: %s", protocol, headerSample, "%02X".format(ecuAddress)))
        var broken = false
        try {
            var stop = readAllObd(text, onVin, progress)
            if (stop == null && isCan) text.appendLine(tr("\nECU je na CAN mreži; KWP2000 deo je za K-liniju."))
            if (stop == null && !isCan) stop = readAllKwp(text, alsoFaults, memory, onVin, progress)
            if (stop != null) text.appendLine(tr("PREKINUTO: %s.", stop))
        } catch (e: IOException) {
            broken = true // what was read so far is still worth keeping
            text.appendLine(tr("PREKINUTO: %s", e.message))
        }
        if (!broken && !isCan) try {
            progress(tr("Vraćam adapter na OBD…"))
            restore(protocolDigit)
        } catch (e: IOException) {
            text.appendLine(tr("Adapter nije vraćen na OBD: %s", e.message))
        }
        text.appendLine(tr("Kraj: %s", LocalDateTime.now().format(stamp)))
        text.appendLine().appendLine(tr("===== Sirova komunikacija ====="))
        elm.transcript().forEach { text.appendLine(it) }
        return Elm.maskVin(text.toString())
    }

    /** An answer that was cut short is asked for once more. */
    private suspend fun twice(ask: suspend () -> ElmReply) = ask().let { if (it.timedOut) ask() else it }

    /** With the OBD header set. Null means standing still; otherwise why reading must stop. */
    private suspend fun speedProblem(): String? {
        val v = twice { elm.send("010D", 2500) }.data(0x41, 0x0D)
        return if (v == null) tr("ECU više ne javlja brzinu") else if (v[0] > 0) tr("auto se pokrenuo") else null
    }

    private suspend fun readAllObd(text: StringBuilder, onVin: (String) -> Unit, progress: (String) -> Unit): String? {
        fun section(name: String) = text.appendLine().appendLine("--- $name")
        suspend fun line(command: String) {
            val r = twice { elm.send(command, 4000) }
            if (r.messages.isNotEmpty() || r.timedOut) text.appendLine("$command: ${r.oneLine}${if (r.timedOut) " TIMEOUT" else ""}")
        }
        progress(tr("OBD: greške i freeze frame"))
        section(tr("Greške (03, 07)"))
        val codes = readCodes()
        text.appendLine(tr("Sačuvane: %s", show(codes.stored))).appendLine(tr("Pending: %s", show(codes.pending)))
        for (frame in 0..2) {
            val r = elm.send("0202%02X".format(frame))
            val d = r.data(0x42, 0x02, frame)
            text.appendLine(tr("Freeze frame %s: %s", frame, if (d != null && d.size >= 2) Dtc.decode(d[0], d[1]) else r.oneLine))
            if (d == null || d.size < 2 || (d[0] == 0 && d[1] == 0)) continue
            for (pid in readSupported(elm, "02", "%02X".format(frame)).filter { it != 0x02 }) {
                val rr = elm.send("02%02X%02X".format(pid, frame))
                val v = rr.data(0x42, pid, frame)
                text.appendLine("  %02X %s: %s".format(pid, Sensors.name(pid), v?.let { Sensors.describe(pid, it) } ?: rr.oneLine))
            }
        }
        // Every PID, also those the ECU does not list: some answer anyway.
        section(tr("Svi PID-ovi (01)"))
        for (pid in 0..0xFF) {
            if (pid % 16 == 0) speedProblem()?.let { return it }
            progress(tr("OBD: PID %02X od FF").format(pid))
            val r = twice { elm.send("01%02X".format(pid), 2500) }
            val d = r.data(0x41, pid)
            if (d != null) text.appendLine("%02X %s: %s%s".format(pid, Sensors.name(pid), Sensors.describe(pid, d), if (pid in supported || pid % 32 == 0) "" else tr("  (nije na listi)")))
            else if (r.timedOut || pid in supported) text.appendLine("%02X: %s".format(pid, r.oneLine))
        }
        progress(tr("OBD: testovi i oznake"))
        section(tr("Testovi (05, 06) i oznake (09)"))
        for (c in listOf("050000", "0600", "0620", "0640")) line(c)
        for (info in listOf(0x00, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A)) line("09%02X".format(info))
        val vin = vinOf(twice { elm.send("0902", 8000) }.messages.filter { it.size > 3 && it[0] == 0x49 && it[1] == 0x02 }.flatMap { it.drop(3) })
        text.appendLine("VIN (09): ${vin ?: tr("ECU ga ne daje")}")
        vin?.let(onVin)
        return null
    }

    private fun vinOf(bytes: List<Int>): String? =
        bytes.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("").trim().takeLast(17)
            .takeIf { it.length == 17 && it.all { c -> c.isLetterOrDigit() } }

    private suspend fun readAllKwp(
        text: StringBuilder, alsoFaults: Set<String>, memory: Boolean, onVin: (String) -> Unit, progress: (String) -> Unit,
    ): String? {
        val original = protocolDigit
        suspend fun enter() {
            if (original != '4' && original != '5') elm.send("ATSP5")
            elm.send("ATAL")
            elm.setPhysicalAddress(ecuAddress)
        }
        suspend fun mustStop(): String? {
            elm.setObdAddress()
            val v = twice { elm.send("010D", 2500) }.data(0x41, 0x0D)
            if (v == null) { // not understood this way: go back to plain OBD to ask
                restore(original)
                return speedProblem().also { if (it == null) enter() }
            }
            elm.setPhysicalAddress(ecuAddress)
            return if (v[0] > 0) tr("auto se pokrenuo") else null
        }
        fun raw(r: ElmReply) = r.oneLine + if (r.timedOut) tr(" TIMEOUT (nepotpuno)") else ""
        enter()

        text.appendLine().appendLine(tr("--- Identifikacija ECU-a (KWP 1A)"))
        for (id in 0x80..0x9F) {
            progress(tr("ECU: identifikacija %02X").format(id))
            val r = twice { elm.readIdentification(id) }
            val d = if (r.timedOut) null else r.data(0x5A, id)
            if (d != null && id == 0x90) {
                val vin = vinOf(d.toList())
                text.appendLine("1A90 VIN: ${vin ?: ascii(d)}")
                vin?.let(onVin)
            } else if (d != null) text.appendLine("1A%02X: %s  \"%s\"".format(id, hex(d), ascii(d)))
            else if (r.messages.isEmpty() || r.timedOut) text.appendLine("1A%02X: %s".format(id, raw(r)))
        }
        mustStop()?.let { return it }

        text.appendLine().appendLine(tr("--- Lista grešaka samog ECU-a (KWP 18 i 17)"))
        val faults = linkedSetOf<Pair<Int, Int>>()
        for (kind in listOf(0, 2)) {
            progress(tr("ECU: lista grešaka"))
            val r = twice { elm.readFaultsByStatus(kind) }
            text.appendLine("18%02XFF00: %s".format(kind, raw(r)))
            val d = r.messages.firstOrNull { it.size > 1 && it[0] == 0x58 } ?: continue
            for (f in d.drop(2).chunked(3).filter { it.size == 3 && (it[0] != 0 || it[1] != 0) }) {
                faults += f[0] to f[1]
                text.appendLine("  ${Dtc.decode(f[0], f[1])} status %02X".format(f[2]))
            }
        }
        for (code in alsoFaults) Dtc.encode(code)?.let { faults += it }
        for ((h, l) in faults)
            text.appendLine("17%02X%02X (${Dtc.decode(h, l)}): %s".format(h, l, raw(twice { elm.readFaultStatus(h, l) })))

        text.appendLine().appendLine(tr("--- Blokovi podataka (KWP 21)"))
        val found = mutableListOf<Int>()
        val refused = sortedMapOf<String, Int>()
        var silent = 0
        for (id in 0..0xFF) {
            if (id % 16 == 0) mustStop()?.let { return it }
            progress(tr("ECU: blok %s od FF, nađeno %s", "%02X".format(id), found.size))
            val r = twice { elm.readLocalId(id) }
            if (r.timedOut) text.appendLine(tr("21%02X: nepotpun odgovor: %s").format(id, r.oneLine))
            val d = if (r.timedOut) null else r.data(0x61, id)
            val no = r.messages.firstOrNull { it.size >= 3 && it[0] == 0x7F && it[1] == 0x21 }
            when {
                d != null -> {
                    found += id
                    text.appendLine("21%02X (${d.size} B): %s  \"%s\"".format(id, hex(d), ascii(d)))
                }
                no != null -> "%02X".format(no[2]).let { refused[it] = (refused[it] ?: 0) + 1 }
                else -> silent++
            }
            // An ECU that speaks this at all at least says no.
            if (id == 15 && found.isEmpty() && refused.isEmpty()) {
                text.appendLine(tr("Posle 16 blokova ECU nije ništa odgovorio (%s), ovaj deo je prekinut.", r.oneLine))
                break
            }
        }
        text.appendLine(tr("Nađeno blokova: %s; odbijeno: %s; bez odgovora: %s", found.size, refused, silent))

        // The same blocks again and again, with known values around them: what changes together belongs together.
        if (found.isNotEmpty()) for (n in 0 until 5) {
            mustStop()?.let { return it }
            text.appendLine().appendLine(tr("--- krug %s, %s", n + 1, LocalDateTime.now().format(stamp)))
            elm.setObdAddress()
            for (pid in listOf(0x0C, 0x0B, 0x04, 0x05, 0x0F, 0x10).filter { it in supported }) {
                val d = elm.send("01%02X".format(pid), 2500).data(0x41, pid)
                text.appendLine("01%02X %s: %s".format(pid, Sensors.name(pid), d?.let { Sensors.describe(pid, it) } ?: tr("bez odgovora")))
            }
            elm.setPhysicalAddress(ecuAddress)
            for (id in found) {
                progress(tr("ECU: krug %s od 5, blok %s", n + 1, "%02X".format(id)))
                val r = twice { elm.readLocalId(id) }
                val d = if (r.timedOut) null else r.data(0x61, id)
                text.appendLine("21%02X: %s".format(id, d?.let(::hex) ?: tr("bez odgovora")))
            }
        }
        if (memory) {
            mustStop()?.let { return it }
            text.appendLine().appendLine(tr("--- Memorija ECU-a (KWP 23, bez otključavanja)"))
            elm.setObdAddress()
            val rpm = elm.send("010C", 2500).data(0x41, 0x0C)
            elm.setPhysicalAddress(ecuAddress)
            if (rpm == null || rpm.any { it != 0 }) text.appendLine(tr("Preskočeno: radi se samo sa ugašenim motorom."))
            else {
                progress(tr("ECU: proba memorije"))
                var open = false
                for (address in listOf(0x080000, 0x0C0000)) {
                    val r = elm.readMemory(address, 16)
                    text.appendLine("23%06X10: %s".format(address, raw(r)))
                    if (r.messages.any { it.size > 1 && it[0] == 0x63 }) open = true
                }
                text.appendLine(if (open) tr("Memorija se može čitati bez otključavanja.") else tr("ECU ne da čitanje memorije bez otključavanja."))
            }
        }
        return null
    }

    private fun ascii(d: IntArray) = d.map { if (it in 0x20..0x7E) it.toChar() else '.' }.joinToString("")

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
            list == null -> tr("ECU nije odgovorio")
            list.isEmpty() -> tr("nema")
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
            /** Learned earlier: used instead of reading it all again, after checking that it is the same car. */
            remembered: Known? = null,
            /** Reconnecting in the middle of something: the car cannot have changed. */
            reconnecting: Boolean = false,
            onProtocol: (Char) -> Unit = {},
            progress: (String) -> Unit = {},
        ): ObdSession {
            progress(tr("Podešavam adapter…"))
            elm.send("ATPC") // a connection that was cut may have left its session with the ECU open
            elm.send("ATZ", 4000)
            for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) elm.send(c)
            val id = elm.send("ATI")
            val volts = elm.send("ATRV")
            if (id.oneLine.isBlank() && volts.oneLine.isBlank())
                throw IOException(tr("Povezano, ali ne odgovara kao ELM327. Proveri IP i port."))

            var last = ""
            var ok = false
            var answering = 0
            var first = emptySet<Int>()
            for (p in protocols) {
                progress(if (p == '0') tr("Tražim ECU…") else tr("Tražim ECU (protokol %s)…", p))
                val r = startEcu(elm, p, retry = p == protocols.first()) { progress(tr("ECU još drži staru vezu, čekam…")) }
                last = r.oneLine
                if ((r.data(0x41, 0x00)?.size ?: 0) >= 4) {
                    ok = true
                    first = Sensors.decodeBitmap(0, r.data(0x41, 0x00)!!.copyOf(4)).filter { it % 0x20 != 0 }.toSet()
                    answering = r.messages.count { it.size > 1 && it[0] == 0x41 && it[1] == 0x00 }
                    break
                }
            }
            if (!ok) throw IOException(tr("ECU ne odgovara (%s). Da li je kontakt uključen?", last))

            val dp = elm.send("ATDP").oneLine
            val dpn = elm.send("ATDPN").oneLine
            dpn.lastOrNull()?.let(onProtocol) // remembered at once, in case the link breaks below
            val isCan = dpn.lastOrNull()?.let { it in "6789ABC" } ?: false
            val hasVolts = parseVolts(volts.oneLine) != null
            val kLine = (dpn.lastOrNull() ?: ' ') in "45"
            if (remembered != null) {
                progress(tr("Proveravam da li je to isto vozilo…"))
                if (first != remembered.supported.filter { it <= 0x20 }.toSet())
                    throw VehicleMismatchException(tr("ECU nudi druge podatke nego kad je vozilo očitano."))
                if (!reconnecting && remembered.calibration.isNotEmpty()) {
                    val now = calibration(elm.send("0904", 8000))
                    if (now.isNotEmpty() && now != remembered.calibration)
                        throw VehicleMismatchException(tr("Softver ECU-a je drugi nego kad je vozilo očitano."))
                }
                val address = addressIn(remembered.header)
                // Not tried while learning (switched off then): try now.
                val blocks = remembered.blocks ?: if (useFiatBlocks && kLine) hasKnownBlocks(elm, address, remembered.supported, progress) else null
                val fiat = useFiatBlocks && blocks == true
                if (fiat) elm.send("ATAL")
                val suffix = if (remembered.adapter == id.oneLine) remembered.suffix
                else if (answering == 1 && 0x0C in remembered.supported) measureSuffix(elm) else ""
                return ObdSession(
                    elm, id.oneLine, volts.oneLine, "$dp [$dpn]", isCan, remembered.header, remembered.supported,
                    Sensors.available(remembered.supported, remembered.samples, hasVolts, fiat), suffix, address,
                    Known("$dp [$dpn]", remembered.header, id.oneLine, remembered.supported, remembered.samples, blocks, suffix, remembered.calibration),
                    fromMemory = true,
                )
            }
            elm.send("ATH1")
            val header = elm.send("0100").oneLine
            elm.send("ATH0")
            progress(tr("Čitam listu podataka…"))
            val supported = readSupported(elm, "01", "")
            val samples = supported.filter(Sensors::needsSample)
                .mapNotNull { pid -> elm.send("01%02X".format(pid)).data(0x41, pid)?.let { pid to it } }.toMap()
            val address = addressIn(header)
            progress(tr("Prepoznajem ECU…"))
            val calibration = calibration(elm.send("0904", 8000))
            val blocks = if (!useFiatBlocks) null else kLine && hasKnownBlocks(elm, address, supported, progress, calibration)
            val sensors = Sensors.available(supported, samples, hasVolts, blocks == true)
            val suffix = if (answering == 1 && 0x0C in supported) measureSuffix(elm) else ""
            return ObdSession(
                elm, id.oneLine, volts.oneLine, "$dp [$dpn]", isCan, header, supported, sensors, suffix, address,
                Known("$dp [$dpn]", header, id.oneLine, supported, samples, blocks, suffix, calibration),
                fromMemory = false,
            )
        }

        /** The sender in a K-line answer with headers on, e.g. 86 F1 *10* 41 00. */
        private fun addressIn(header: String) = header.replace(" ", "").drop(4).take(2).toIntOrNull(16) ?: 0x10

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
        private suspend fun hasKnownBlocks(
            elm: Elm, address: Int, supported: Set<Int>, progress: (String) -> Unit, calibration: String? = null,
        ): Boolean {
            if (0x0B !in supported || 0x05 !in supported) return false
            progress(tr("Prepoznajem ECU…"))
            val software = calibration ?: calibration(elm.send("0904", 8000))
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
