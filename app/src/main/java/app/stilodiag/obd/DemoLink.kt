package app.stilodiag.obd

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sin

/**
 * Fake ELM327 for trying the app without a car. The values are invented and say
 * nothing about what the real ECU supports. After clearing, P0046 comes back on the
 * first simulated lift-off later than [faultReturnsMs].
 */
class DemoLink(
    private val replyMs: Long = 60,
    private val faultReturnsMs: Long = 20_000,
    private val engineRunning: () -> Boolean = { true },
    private val can: Boolean = false,
    /** Answer like the ECU of the real car, with its manufacturer blocks. */
    private val fiat: Boolean = false,
    /** Test hook: extra delay in ms for a command, -1 = never answer, -2 = drop the link. */
    private val glitch: (String) -> Long = { 0 },
) : Link {
    private val out = LinkedBlockingQueue<ByteArray>()
    private val line = StringBuilder()
    private val t0 = System.nanoTime()
    private var echo = true
    private var headers = false
    private var proto = '0'
    private var fault = true
    private var clearedAt = 0L
    private var lastLoad = 0.0
    @Volatile private var closed = false

    private fun now() = (System.nanoTime() - t0) / 1_000_000

    override fun read(timeoutMs: Int): ByteArray? {
        if (closed) throw IOException("Veza je zatvorena.")
        val r = out.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        if (closed || (r != null && r.isEmpty())) throw IOException("Adapter je prekinuo vezu.")
        return r
    }

    override fun write(bytes: ByteArray) {
        if (closed) throw IOException("Veza je zatvorena.")
        for (b in bytes) {
            val c = b.toInt().toChar()
            if (c != '\r') {
                line.append(c)
                continue
            }
            val cmd = line.toString().trim()
            line.clear()
            val prefix = if (echo) "$cmd\r" else ""
            val reply = "$prefix${answer(cmd)}\r\r>".toByteArray()
            val g = glitch(cmd)
            if (g == -1L) continue
            if (g == -2L) {
                out.put(ByteArray(0))
                continue
            }
            val wait = (if (cmd.startsWith("AT")) 2 else replyMs) + g
            Thread { Thread.sleep(wait); out.put(reply) }.apply { isDaemon = true }.start()
        }
    }

    override fun close() {
        closed = true
        out.put(ByteArray(0))
    }

    /** 16 s cycle: accelerate for 10 s, lift off, coast. */
    private fun load(): Double {
        val p = (now() % 16_000) / 1000.0
        return if (p < 10) 30 + 5.5 * p else max(0.0, 14 - 4 * (p - 10))
    }

    private fun rpm(): Double {
        if (!engineRunning()) return 0.0
        val p = (now() % 16_000) / 1000.0
        return if (p < 10) 1300 + 170 * p else 3000 - 280 * (p - 10)
    }

    private fun updateFault() {
        val l = load()
        if (lastLoad > 60 && l < 20 && !fault && now() - clearedAt > faultReturnsMs) fault = true
        lastLoad = l
    }

    private fun b(v: Double) = "%02X".format(v.toInt().coerceIn(0, 255))
    private fun w(v: Double) = "%04X".format(v.toInt().coerceIn(0, 65535))

    private fun answer(command: String): String {
        // "010C1": the trailing digit is the number of expected replies
        val c = if (command.length == 5 && command.startsWith("01")) command.take(4) else command
        if (c.startsWith("AT")) {
            when (c) {
                "ATZ" -> return "\r\rELM327 v1.5".also { echo = true }
                "ATI" -> return "ELM327 v1.5 (DEMO)"
                "ATRV" -> return "%.1fV".format(java.util.Locale.ROOT, 13.9 + 0.3 * sin(now() / 4000.0))
                "ATE0" -> echo = false
                "ATH1" -> headers = true
                "ATH0" -> headers = false
                "ATDP" -> return if (can) "AUTO, ISO 15765-4 (CAN 11/500)" else "AUTO, ISO 14230-4 (KWP FAST)"
                "ATDPN" -> return if (can) "A6" else "A5"
            }
            if (c.startsWith("ATSP")) proto = c[4]
            return "OK"
        }
        updateFault()
        val data = when (c) {
            "0100" -> "4100983B8011" // 01 04 05 0B 0C 0D 0F 10 11 1C
            "0120" -> "412080002001" // 21 33
            "0140" -> "414000800001" // 49
            "0160" -> "416000018000" // 70 71
            "0133" -> "413362"
            "0149" -> "4149" + b(load() * 2.4)
            "0170" -> "417003" + w((98 + max(0.0, load() - 25) * 1.95) * 32) + w((98 + max(0.0, load() - 25) * 1.8) * 32) + "0000000000"
            "0171" -> "417103" + b((80 - load() * 0.6) * 2.55) + b((77 - load() * 0.6) * 2.55) + "000000"
            "0101" -> if (fault) "410181000000" else "410100000000"
            "0104" -> "4104" + b(load() * 2.55)
            "0105" -> "4105" + b(80 + 40.0)
            "010B" -> "410B" + b(98 + max(0.0, load() - 25) * 1.8)
            "010C" -> "410C" + w(rpm() * 4)
            "010D" -> "410D" + b(rpm() / 38)
            "010F" -> "410F" + b(22 + 40.0)
            "0110" -> "4110" + w((8 + load() * 0.8) * 100)
            "0111" -> "4111" + b(load() * 2.2)
            "011C" -> "411C06"
            "0121" -> "41210010"
            "03" -> when {
                can -> if (fault) "43010046" else "4300"
                fault -> "43004600000000"
                else -> "43000000000000"
            }
            "07" -> if (can) "4700" else "47000000000000"
            "04" -> {
                fault = false
                clearedAt = now()
                "44"
            }
            "020000" -> "420000583B0000"
            "020200" -> if (fault) "4202000046" else "4202000000"
            "020400" -> "42040026"
            "020500" -> "4205007B"
            "020B00" -> "420B0069"
            "020C00" -> "420C001F40"
            "020D00" -> "420D0046"
            "020F00" -> "420F0041"
            "0904" -> if (fiat) "49040131303337\r49040233373138\r49040338393030\r49040430303030" else if (can) "013\r0: 490401463030\r1: 53494D2D54455354\r2: 2D30310000000000" else "NO DATA"
            "1800FF00" -> "58010046E0"
            "170046" -> "57010046E0"
            "1A91" -> "5A913535313930383538"
            else -> when {
                fiat && c == "21A1" -> "61A10BA4101A0064" + w((98 + max(0.0, load() - 25) * 1.95) * 10) +
                    w((98 + max(0.0, load() - 25) * 1.8) * 10) + w((75 - load() * 0.4) * 100) + "03FA0B0F" + w((80 + 273.15) * 10) + "0B16"
                fiat && c == "21A0" -> "61A0" + w(rpm()) + "000000440233" + "01F2012D01F00C560C600779"
                fiat && c in listOf("21A2", "21A3") -> "61" + c.drop(2) + "02500000AA80000803370111009D00500178028C"
                c == "2101" -> "6101" + w(rpm()) + w(120.0) + "0055"
                c == "2110" -> "61105A4641313932303030303030303030303030" + "11"
                c.startsWith("21") -> "7F2112"
                else -> "NO DATA"
            }
        }
        val full = if (headers && data.startsWith("4")) (if (can) "7E806$data" else "86F110${data}AA") else data
        return if (c == "0100" && proto == '0' && !headers) "SEARCHING...\r$full" else full
    }
}
