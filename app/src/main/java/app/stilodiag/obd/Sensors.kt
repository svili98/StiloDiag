package app.stilodiag.obd

import app.stilodiag.tr
import java.util.Locale
import kotlin.math.abs

/** How often a value is worth reading; the adapter reads one at a time, so this decides what stays fast. */
enum class Rate { High, Medium, Low }

/**
 * One value that can be followed. Several sensors may share a [pid] and are then read together.
 * Newer PIDs start with a byte that says which of their values exist: [maskBit].
 * [pairKey] is the commanded value to show together with this (actual) one.
 */
class Sensor(
    val pid: Int,
    val key: String,
    /** Key of the name, see [title]. */
    val label: String,
    val unit: String,
    val bytes: Int,
    val rate: Rate,
    val maskBit: Int = -1,
    val pairKey: String? = null,
    /** "zadato" or "stvarno" for the two halves of a pair. */
    val role: String = "",
    private val arg: String = "",
    private val decode: (IntArray) -> Double,
) {
    /** Name without the role. */
    val title: String get() = if (arg.isEmpty()) tr(label) else tr(label, arg)
    val name: String get() = if (role.isEmpty()) title else "$title, ${tr(role)}"

    /** Null when the answer is too short or says that this value does not exist. */
    fun value(d: IntArray): Double? = when {
        d.size < bytes -> null
        maskBit >= 0 && (d[0] shr maskBit) and 1 == 0 -> null
        else -> decode(d)
    }
}

object Sensors {
    private fun w(d: IntArray, i: Int = 0) = d[i] * 256 + d[i + 1]
    private fun pct(d: IntArray) = d[0] * 100 / 255.0
    private fun temp(d: IntArray) = d[0] - 40.0

    /** The adapter's own reading, at the OBD socket. Costs no time on the car's bus. */
    val adapterVoltage = Sensor(-1, "ATRV", "Napon (OBD utičnica)", "V", 0, Rate.High) { 0.0 }

    /** Computed: manifold minus barometric pressure. */
    val boost = Sensor(-2, "BOOST", "Nadpritisak turbine (MAP − atmosferski)", "kPa", 0, Rate.High) { 0.0 }

    private fun one(pid: Int, name: String, unit: String, rate: Rate, f: (IntArray) -> Double) =
        Sensor(pid, "%02X".format(pid), name, unit, 1, rate, decode = f)

    private fun two(pid: Int, name: String, unit: String, rate: Rate, f: (IntArray) -> Double) =
        Sensor(pid, "%02X".format(pid), name, unit, 2, rate, decode = f)

    /** Commanded and actual value of the same thing, shown on one chart. */
    private fun pair(
        pid: Int, name: String, unit: String, rate: Rate, bits: Pair<Int, Int>, offsets: Pair<Int, Int>, width: Int, scale: Double,
        keys: Pair<String, String> = "z" to "s",
    ): List<Sensor> {
        val p = "%02X".format(pid)
        fun at(o: Int): (IntArray) -> Double = { (if (width == 2) w(it, o) else it[o]) * scale }
        return listOf(
            Sensor(pid, "$p.${keys.first}", name, unit, offsets.first + width, rate, bits.first, role = "zadato", decode = at(offsets.first)),
            Sensor(pid, "$p.${keys.second}", name, unit, offsets.second + width, rate, bits.second, "$p.${keys.first}", "stvarno", decode = at(offsets.second)),
        )
    }

    private fun masked(pid: Int, suffix: String, name: String, unit: String, rate: Rate, bit: Int, bytes: Int, f: (IntArray) -> Double) =
        Sensor(pid, "%02X.%s".format(pid, suffix), name, unit, bytes, rate, bit, decode = f)

    val all: List<Sensor> = buildList {
        // Boost first: this is what the app is for.
        addAll(pair(0x70, "Pritisak turbine", "kPa", Rate.High, 0 to 1, 1 to 3, 2, 0.03125))
        addAll(pair(0x70, "Pritisak turbine B", "kPa", Rate.Medium, 3 to 4, 5 to 7, 2, 0.03125, "zb" to "sb"))
        addAll(pair(0x71, "Položaj aktuatora turbine (VGT)", "%", Rate.High, 0 to 1, 1 to 2, 1, 100 / 255.0))
        addAll(pair(0x71, "Položaj aktuatora B (VGT)", "%", Rate.Medium, 3 to 4, 3 to 4, 1, 100 / 255.0, "zb" to "sb"))
        addAll(pair(0x72, "Wastegate", "%", Rate.High, 0 to 1, 1 to 2, 1, 100 / 255.0))
        add(one(0x0B, "Pritisak usisa (MAP)", "kPa", Rate.High) { it[0].toDouble() })
        add(masked(0x87, "a", "Pritisak usisa (MAP, precizno)", "kPa", Rate.High, 0, 3) { w(it, 1) * 0.03125 })
        add(two(0x0C, "Obrtaji", "o/min", Rate.High) { w(it) / 4.0 })
        add(one(0x04, "Opterećenje motora", "%", Rate.High, ::pct))
        add(one(0x49, "Pedala gasa D", "%", Rate.High, ::pct))
        add(one(0x4A, "Pedala gasa E", "%", Rate.Medium, ::pct))
        add(one(0x4B, "Pedala gasa F", "%", Rate.Medium, ::pct))
        add(one(0x5A, "Pedala gasa, relativno", "%", Rate.Medium, ::pct))
        add(two(0x10, "Protok vazduha (MAF)", "g/s", Rate.Medium) { w(it) / 100.0 })
        add(masked(0x66, "a", "Protok vazduha A", "g/s", Rate.Medium, 0, 3) { w(it, 1) / 32.0 })
        add(masked(0x66, "b", "Protok vazduha B", "g/s", Rate.Medium, 1, 5) { w(it, 3) / 32.0 })
        add(one(0x11, "Položaj leptira/gasa", "%", Rate.Medium, ::pct))
        add(one(0x45, "Leptir, relativno", "%", Rate.Medium, ::pct))
        add(one(0x47, "Leptir B", "%", Rate.Medium, ::pct))
        add(one(0x48, "Leptir C", "%", Rate.Medium, ::pct))
        add(one(0x4C, "Zadati položaj leptira", "%", Rate.Medium, ::pct))
        addAll(pair(0x6A, "Klapna usisa", "%", Rate.Medium, 0 to 1, 1 to 2, 1, 100 / 255.0))
        addAll(pair(0x6C, "Leptir", "%", Rate.Medium, 0 to 1, 1 to 2, 1, 100 / 255.0))
        add(one(0x0D, "Brzina", "km/h", Rate.Medium) { it[0].toDouble() })
        addAll(pair(0x69, "EGR", "%", Rate.Medium, 0 to 1, 1 to 2, 1, 100 / 255.0))
        add(one(0x2C, "Zadati EGR", "%", Rate.Medium, ::pct))
        add(one(0x2D, "Greška EGR", "%", Rate.Medium) { it[0] * 100 / 128.0 - 100 })
        addAll(pair(0x6D, "Pritisak goriva (rail)", "kPa", Rate.Medium, 0 to 1, 1 to 3, 2, 10.0))
        add(two(0x23, "Pritisak goriva (rail)", "kPa", Rate.Medium) { w(it) * 10.0 })
        add(two(0x22, "Pritisak goriva, relativno", "kPa", Rate.Medium) { w(it) * 0.079 })
        add(two(0x59, "Pritisak goriva, apsolutno", "kPa", Rate.Medium) { w(it) * 10.0 })
        add(one(0x0A, "Pritisak goriva", "kPa", Rate.Medium) { it[0] * 3.0 })
        add(two(0x5D, "Početak ubrizgavanja", "°", Rate.Medium) { w(it) / 128.0 - 210 })
        add(two(0x5E, "Potrošnja goriva", "l/h", Rate.Medium) { w(it) / 20.0 })
        add(one(0x0E, "Predpaljenje", "°", Rate.Medium) { it[0] / 2.0 - 64 })
        add(one(0x61, "Traženi obrtni moment", "%", Rate.Medium) { it[0] - 125.0 })
        add(one(0x62, "Stvarni obrtni moment", "%", Rate.Medium) { it[0] - 125.0 })
        add(two(0x43, "Apsolutno opterećenje", "%", Rate.Medium) { w(it) * 100 / 255.0 })
        add(two(0x42, "Napon (ECU)", "V", Rate.Medium) { w(it) / 1000.0 })
        add(masked(0x6F, "a", "Pritisak na ulazu kompresora", "kPa", Rate.Medium, 0, 2) { it[1].toDouble() })
        add(masked(0x73, "a", "Pritisak izduva", "kPa", Rate.Medium, 0, 3) { w(it, 1) * 0.01 })
        add(masked(0x74, "a", "Obrtaji turbine", "o/min", Rate.Medium, 0, 3) { w(it, 1) * 10.0 })
        for (i in 0..3) add(Sensor(0x06 + i, "%02X".format(0x06 + i), "Korekcija goriva %s", "%", 1, Rate.Medium, arg = "${i + 1}") { it[0] * 100 / 128.0 - 100 })
        add(two(0x44, "Zadata lambda", "", Rate.Medium) { w(it) / 32768.0 })
        // Slow by nature.
        add(one(0x05, "Temperatura motora", "°C", Rate.Low, ::temp))
        add(one(0x0F, "Temperatura usisa", "°C", Rate.Low, ::temp))
        add(one(0x33, "Atmosferski pritisak", "kPa", Rate.Low) { it[0].toDouble() })
        add(one(0x46, "Spoljna temperatura", "°C", Rate.Low, ::temp))
        add(one(0x5C, "Temperatura ulja", "°C", Rate.Low, ::temp))
        add(masked(0x67, "a", "Temperatura motora 1", "°C", Rate.Low, 0, 2) { it[1] - 40.0 })
        add(masked(0x67, "b", "Temperatura motora 2", "°C", Rate.Low, 1, 3) { it[2] - 40.0 })
        add(masked(0x68, "a", "Temperatura usisa 1", "°C", Rate.Low, 0, 2) { it[1] - 40.0 })
        add(masked(0x77, "a", "Temperatura iza interkulera", "°C", Rate.Low, 0, 2) { it[1] - 40.0 })
        add(masked(0x78, "a", "Temperatura izduva 1", "°C", Rate.Low, 0, 3) { w(it, 1) * 0.1 - 40 })
        add(masked(0x78, "b", "Temperatura izduva 2", "°C", Rate.Low, 1, 5) { w(it, 3) * 0.1 - 40 })
        add(masked(0x75, "a", "Temperatura na ulazu kompresora", "°C", Rate.Low, 0, 2) { it[1] - 40.0 })
        add(masked(0x75, "b", "Temperatura na izlazu kompresora", "°C", Rate.Low, 1, 3) { it[2] - 40.0 })
        add(two(0x3C, "Temperatura katalizatora", "°C", Rate.Low) { w(it) / 10.0 - 40 })
        add(one(0x2F, "Nivo goriva", "%", Rate.Low, ::pct))
        add(two(0x63, "Referentni moment", "Nm", Rate.Low) { w(it).toDouble() })
        add(two(0x1F, "Vreme od paljenja", "s", Rate.Low) { w(it).toDouble() })
        add(two(0x21, "Pređeno sa lampicom", "km", Rate.Low) { w(it).toDouble() })
        add(two(0x31, "Pređeno od brisanja", "km", Rate.Low) { w(it).toDouble() })
        add(one(0x30, "Zagrevanja od brisanja", "", Rate.Low) { it[0].toDouble() })
        add(two(0x4D, "Vreme sa lampicom", "min", Rate.Low) { w(it).toDouble() })
        add(two(0x4E, "Vreme od brisanja", "min", Rate.Low) { w(it).toDouble() })
    }

    /**
     * Blocks of the Bosch ECU in the Stilo 1.9 JTD 115 (software [fiatSoftware]), read with KWP2000 service 21.
     * Found by scanning that car: RPM, actual boost, intake and coolant temperature agree with standard OBD.
     * The rest of each block is unknown and kept as raw bytes in the log.
     */
    const val BLOCK = 0x2100
    val fiatSoftware = listOf("1037371889")
    private fun kelvin(d: IntArray, word: Int) = w(d, word * 2) / 10.0 - 273.15
    val fiat: List<Sensor> = listOf(
        Sensor(BLOCK + 0xA1, "A1.z", "Pritisak turbine (Fiat)", "kPa", 20, Rate.High, role = "zadato") { w(it, 6) / 10.0 },
        Sensor(BLOCK + 0xA1, "A1.s", "Pritisak turbine (Fiat)", "kPa", 20, Rate.High, pairKey = "A1.z", role = "stvarno") { w(it, 8) / 10.0 },
        Sensor(BLOCK + 0xA1, "A1.d", "Solenoid turbine, rad (Fiat)", "%", 20, Rate.High) { w(it, 10) / 100.0 },
        Sensor(BLOCK + 0xA1, "A1.c", "Temperatura motora (Fiat)", "°C", 20, Rate.Low) { kelvin(it, 8) },
        Sensor(BLOCK + 0xA1, "A1.i", "Temperatura usisa (Fiat)", "°C", 20, Rate.Low) { kelvin(it, 7) },
        Sensor(BLOCK + 0xA0, "A0", "Fiat blok A0 (sirovo, prvo su obrtaji)", "", 2, Rate.Medium) { w(it).toDouble() },
        Sensor(BLOCK + 0xA2, "A2", "Fiat blok A2 (sirovo)", "", 2, Rate.Low) { w(it).toDouble() },
        Sensor(BLOCK + 0xA3, "A3", "Fiat blok A3 (sirovo)", "", 2, Rate.Low) { w(it).toDouble() },
    )

    /** Does block A1 say the same as standard OBD read at the same time? If not, it means something else on this car. */
    fun fiatBlockFits(a1: IntArray, mapKpa: Double, coolant: Double): Boolean =
        a1.size >= 20 && abs(w(a1, 8) / 10.0 - mapKpa) <= 8 && abs(kelvin(a1, 8) - coolant) <= 4

    private val byPid = all.groupBy { it.pid }

    /** Status words and fixed facts, shown in the report but pointless to follow. */
    private val notFollowed = setOf(0x01, 0x02, 0x03, 0x12, 0x13, 0x1C, 0x1D, 0x1E, 0x41, 0x4F, 0x50, 0x51, 0x5F, 0x65)

    fun of(pid: Int): Sensor? = byPid[pid]?.first()

    /** Values not in the table are still followed and logged as raw bytes, so nothing the ECU gives is lost. */
    private fun raw(pid: Int) = Sensor(pid, "%02X".format(pid), "PID %s (sirovo)", "", 1, Rate.Low, arg = "%02X".format(pid)) { d ->
        d.take(4).fold(0.0) { acc, b -> acc * 256 + b }
    }

    /** True when an answer is needed to know which values of this PID exist. */
    fun needsSample(pid: Int) = byPid[pid]?.any { it.maskBit >= 0 } == true

    fun available(supported: Set<Int>, samples: Map<Int, IntArray>, adapterVolts: Boolean, fiatBlocks: Boolean = false): List<Sensor> = buildList {
        if (fiatBlocks) addAll(fiat)
        for (s in all) if (s.pid in supported && (s.maskBit < 0 || samples[s.pid]?.let(s::value) != null)) add(s)
        if (0x0B in supported && 0x33 in supported) add(0, boost)
        if (adapterVolts) add(adapterVoltage)
        for (pid in supported) if (pid !in notFollowed && none { it.pid == pid }) add(raw(pid))
    }

    /** What matters for a boost fault, for the "Turbo" preset. */
    val turboKeys = setOf(
        "A1.z", "A1.s", "A1.d", "70.z", "70.s", "71.z", "71.s", "72.z", "72.s", "BOOST", "0B", "87.a", "0C", "04", "49", "10", "0D", "42", "ATRV", "05", "33",
    )

    fun name(pid: Int) = of(pid)?.title ?: when (pid) {
        0x01 -> tr("Status i broj grešaka")
        0x03 -> tr("Status goriva")
        0x13 -> tr("Lambda sonde")
        0x1C -> tr("OBD standard")
        0x41 -> tr("Status provera u ovoj vožnji")
        else -> tr("(nije u tabeli)")
    }

    fun describe(pid: Int, d: IntArray): String {
        val known = byPid[pid].orEmpty().mapNotNull { s -> s.value(d)?.let { s to it } }
        val raw = tr("sirovo") + " " + d.joinToString("") { "%02X".format(it) }
        return when {
            known.size == 1 && byPid[pid]!!.size == 1 -> "${format(known[0].second)} ${known[0].first.unit}"
            known.isNotEmpty() -> known.joinToString { "${it.first.name}: ${format(it.second)} ${it.first.unit}" } + " ($raw)"
            pid == 0x01 && d.isNotEmpty() ->
                tr("lampica %s, grešaka: %s", if (d[0] and 0x80 != 0) tr("UKLJUČENA") else tr("isključena"), d[0] and 0x7F)
            else -> raw
        }
    }

    fun format(v: Double): String = when {
        v == Math.rint(v) -> "%d".format(v.toLong())
        abs(v) >= 100 -> "%.0f".format(Locale.ROOT, v)
        else -> "%.1f".format(Locale.ROOT, v)
    }

    /** Bitmap answer to PID 00/20/40/...: the first bit is base+1. */
    fun decodeBitmap(base: Int, map: IntArray): Set<Int> =
        (0 until 32).filter { map[it / 8] and (0x80 shr (it % 8)) != 0 }.map { base + it + 1 }.filter { it <= 0xFF }.toSet()
}
