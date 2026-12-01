package app.stilodiag.obd

import app.stilodiag.tr
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Raw byte link to the adapter. Blocking; called only from background threads. */
interface Link {
    /** Null means nothing arrived in time. Throws IOException when the link is gone. */
    fun read(timeoutMs: Int): ByteArray?
    fun write(bytes: ByteArray)
    fun close()

    /** Whether [reopen] can do anything. */
    val reopens: Boolean get() = false

    /** Replaces the connection by a fresh one to the same adapter. False when the adapter did not take it. */
    fun reopen(): Boolean = false
}

class ElmReply(val command: String, val raw: String, val elapsedMs: Long, val timedOut: Boolean) {
    /** Payload of each response message, e.g. 41 0C 0C 80. Empty when there was no data. */
    val messages: List<IntArray> = ElmParser.parse(raw)
    val oneLine: String = raw.trim().replace(Regex("[\r\n]+"), " | ")

    /** False when there is something worth explaining later: timeout, no data, or a refusal by the ECU. */
    val ok: Boolean
        get() = !timedOut &&
            if (command.startsWith("AT")) !oneLine.contains('?')
            else messages.isNotEmpty() && messages.all { it[0] != 0x7F }

    /** Data bytes of the first positive answer that starts with [prefix]. */
    fun data(vararg prefix: Int): IntArray? = messages
        .firstOrNull { m -> m.size > prefix.size && prefix.indices.all { m[it] == prefix[it] } }
        ?.let { it.copyOfRange(prefix.size, it.size) }
}

object ElmParser {
    private val noise = Regex("""SEARCHING\.*|BUS ?INIT: ?\.*(OK)?""", RegexOption.IGNORE_CASE)
    private val hex = Regex("^[0-9A-F]+$")
    private val canSegment = Regex("^[0-9A-F]:([0-9A-F]*)$")

    fun parse(raw: String): List<IntArray> {
        val result = mutableListOf<IntArray>()
        val segments = StringBuilder()
        var expected = -1
        for (l in noise.replace(raw, "\r").split('\r', '\n')) {
            val line = l.replace(" ", "").replace("\u0000", "").uppercase()
            if (line.isEmpty()) continue
            val seg = canSegment.find(line)
            when {
                seg != null -> segments.append(seg.groupValues[1])
                line.length == 3 && hex.matches(line) -> expected = line.toInt(16) // CAN multi-frame length
                line.length % 2 == 0 && hex.matches(line) -> result += bytes(line)
                // everything else is status text: NO DATA, ?, STOPPED, ...
            }
        }
        if (segments.isNotEmpty() && segments.length % 2 == 0) {
            val b = bytes(segments.toString())
            result += if (expected in 0 until b.size) b.copyOf(expected) else b
        }
        return result
    }

    private fun bytes(s: String) = IntArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16) }
}

class Elm(
    private val link: Link,
    /** Every exchange as text, and whether it went well. */
    private val onLine: (text: String, ok: Boolean) -> Unit = { _, _ -> },
) {
    private val mutex = Mutex()
    private val transcript = ArrayDeque<String>()

    suspend fun send(command: String, timeoutMs: Int = 5000): ElmReply {
        require(readOnly.matches(command)) { "Odbijeno: '$command' nije komanda za čitanje." }
        return mutex.withLock { exchange(command, timeoutMs) }
    }

    /** The only command in the app that changes anything in the car: Mode 04. */
    suspend fun sendClearCodes(): ElmReply = mutex.withLock { exchange("04", 10000) }

    /** KWP2000 to one ECU instead of "whoever answers OBD". Adapter setting only. */
    suspend fun setPhysicalAddress(address: Int): ElmReply =
        mutex.withLock { exchange("ATSH81%02XF1".format(address and 0xFF), 2000) }

    /** Back to the standard KWP2000 header for OBD requests. Adapter setting only. */
    suspend fun setObdAddress(): ElmReply = mutex.withLock { exchange("ATSHC233F1", 2000) }

    /** KWP2000 service 21: reads one manufacturer data block. Reading only; nothing else of KWP2000 can be sent. */
    suspend fun readLocalId(id: Int): ElmReply = mutex.withLock { exchange("21%02X".format(id and 0xFF), 2500, IDLE_MS) }

    /** KWP2000 service 1A: ECU identification; 90 is the VIN. */
    suspend fun readIdentification(id: Int): ElmReply {
        require(id in 0x80..0x9F)
        return mutex.withLock { exchange("1A%02X".format(id), 2500, IDLE_MS) }
    }

    /** KWP2000 service 18: the ECU's own fault list with status bytes. Reads only. */
    suspend fun readFaultsByStatus(kind: Int): ElmReply {
        require(kind in 0..3)
        return mutex.withLock { exchange("18%02XFF00".format(kind), 4000) }
    }

    /** KWP2000 service 17: status and surroundings of one fault. Reads only. */
    suspend fun readFaultStatus(high: Int, low: Int): ElmReply =
        mutex.withLock { exchange("17%02X%02X".format(high and 0xFF, low and 0xFF), 4000) }

    /**
     * KWP2000 service 23: reads a few bytes of program memory. Never unlocks anything; a protected ECU says no.
     * Limited to the flash area, as reading hardware registers could have side effects.
     */
    suspend fun readMemory(address: Int, length: Int): ElmReply {
        require(address in 0x080000..0x0FFFF0 && length in 1..16)
        return mutex.withLock { exchange("23%06X%02X".format(address, length), 4000) }
    }

    /** One manufacturer block between normal OBD requests; the header is switched there and back as one step. */
    suspend fun readBlock(address: Int, id: Int): ElmReply = mutex.withLock {
        exchange("ATSH81%02XF1".format(address and 0xFF), 2000)
        val r = exchange("21%02X".format(id and 0xFF), 2500, IDLE_MS)
        exchange("ATSHC233F1", 2000)
        r
    }

    fun transcript(): List<String> = synchronized(transcript) { transcript.toList() }

    fun close() = link.close()

    private fun log(text: String, ok: Boolean) {
        val line = maskVin(text)
        synchronized(transcript) {
            transcript.addLast("${LocalTime.now().format(clock)}  $line")
            while (transcript.size > 2000) transcript.removeFirst()
        }
        onLine(line, ok)
    }

    /** [idleMs]: give up this long after the last piece of a reply that has begun; 0 = wait for the whole [timeoutMs]. */
    private fun exchange(command: String, timeoutMs: Int, idleMs: Int = 0): ElmReply = try {
        exchangeOrThrow(command, timeoutMs, idleMs)
    } catch (e: IOException) {
        log("> ${command.padEnd(8)} ! ${e.message}", false)
        throw e
    }

    private fun exchangeOrThrow(command: String, timeoutMs: Int, idleMs: Int): ElmReply {
        val start = System.nanoTime()
        fun ms() = (System.nanoTime() - start) / 1_000_000
        link.write("$command\r".toByteArray(Charsets.US_ASCII))

        val sb = StringBuilder()
        val pieces = StringBuilder()
        var timedOut = false
        while (!sb.contains('>')) {
            var left = timeoutMs - ms().toInt()
            // Starting up the bus is slow and announced by text; a reply itself comes without pauses.
            if (idleMs > 0 && sb.isNotBlank() && "BUS" !in sb && "SEARCH" !in sb) left = minOf(left, idleMs)
            val chunk = if (left > 0) link.read(left) else null
            if (chunk == null) {
                timedOut = true
                break
            }
            sb.append(String(chunk, Charsets.US_ASCII))
            pieces.append(" ${chunk.size}B@${ms()}")
        }
        var text = sb.toString().replace(">", "").replace("\u0000", "")
        // Drop the echoed command (echo is on until ATE0 has been processed).
        if (text.trimStart().startsWith(command, ignoreCase = true) && text.trimStart().drop(command.length).startsWith("\r"))
            text = text.trimStart().drop(command.length)

        val reply = ElmReply(command, text, ms(), timedOut)
        // The VIN is personal, so it does not go into transcripts and the diary, only where the user asked for it.
        val shown = if (command in vinCommands && reply.messages.any { it.size > 4 }) "[VIN]" else reply.oneLine
        log("> ${command.padEnd(8)} < $shown  [${reply.elapsedMs} ms${if (timedOut) ", TIMEOUT, delovi:${pieces.ifEmpty { " nema" }}" else ""}]", reply.ok)
        if (timedOut) resync()
        return reply
    }

    /**
     * After a timeout, a late answer must not be read as the reply to the next command.
     * So wait for the overdue '>' prompt, then for silence, before going on.
     */
    private fun resync() {
        log("(resync)", false)
        try {
            // A space interrupts a running request. A bare CR would make an idle ELM327 repeat its last command.
            link.write(" ".toByteArray())
            if (promptThenQuiet(if (link.reopens) 400 else 2000)) return
            // Seen on a real adapter: the WiFi part sits on the end of a reply until something else is sent.
            link.write("ATI\r".toByteArray())
            if (promptThenQuiet(if (link.reopens) 1200 else 6000)) return
        } catch (e: IOException) {
            if (!link.reopens) throw e
        }
        if (link.reopens && reopened()) return
        // Continuing would risk matching answers to the wrong question.
        throw IOException(tr("Adapter je prestao da odgovara."))
    }

    /**
     * Seen on a real adapter: its WiFi part stops in the middle of a long reply, while the ELM327 behind it works on
     * and keeps the session with the ECU. A new connection is enough then; a reset would lose that session, and the ECU
     * takes a new one only after 5 s. Nothing is sent to the car here, and no command is repeated.
     */
    private fun reopened(): Boolean {
        val start = System.nanoTime()
        if (!link.reopen()) return false
        repeat(2) {
            link.write("ATI\r".toByteArray())
            val text = StringBuilder()
            if (!promptThenQuiet(1500, text)) return@repeat
            // Echo is on only after a reset: then all the settings are gone too.
            if ("ATI" in text.toString().uppercase()) return false
            if (!AdapterSearch.looksLikeElm(text.toString())) return@repeat
            log("(nova veza sa adapterom posle zastoja, ${(System.nanoTime() - start) / 1_000_000} ms)", false)
            return true
        }
        return false
    }

    private fun promptThenQuiet(timeoutMs: Int, text: StringBuilder = StringBuilder()): Boolean {
        var promptSeen = false
        val start = System.nanoTime()
        fun left() = timeoutMs - ((System.nanoTime() - start) / 1_000_000).toInt()
        while (promptSeen || left() > 0) {
            val chunk = link.read(if (promptSeen) 500 else left().coerceAtLeast(1))
            chunk?.let { text.append(String(it, Charsets.US_ASCII)) }
            if (chunk == null) {
                if (promptSeen) return true
            } else if (chunk.contains('>'.code.toByte())) {
                promptSeen = true
            }
        }
        return false
    }

    companion object {
        /** Between two pieces of one reply; on the real car they are tens of ms apart. */
        private const val IDLE_MS = 700

        private val vinCommands = setOf("0902", "1A90")

        /** "ZFA" and the 14 characters after it, as hex: a Fiat VIN. Manufacturer blocks may contain it. */
        private val vin = Regex("5A ?46 ?41(?: ?[0-9A-F]{2}){14}", RegexOption.IGNORE_CASE)
        fun maskVin(s: String) = vin.replace(s, "[VIN]")

        private val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

        /** Adapter setup and read-only OBD services. Mode 04, 08 and all others are refused. */
        private val readOnly = Regex(
            "^AT(Z|I|RV|DP|DPN|PC|E0|L0|S0|AL|H[01]|SP[0-9A]|AT[012])$|^(01|02|05|06|09)[0-9A-F]{2,5}$|^(03|07)$"
        )
    }
}
