package app.stilodiag.obd

/**
 * One value that can be followed. [pid] -1 is the adapter's own voltage reading (ATRV),
 * which is measured at the OBD socket and costs no time on the car's bus.
 */
class Sensor(
    val pid: Int,
    val key: String,
    val name: String,
    val unit: String,
    val bytes: Int,
    val fast: Boolean,
    val decode: (IntArray) -> Double,
)

object Sensors {
    private fun w(d: IntArray) = d[0] * 256 + d[1]
    private fun pct(d: IntArray) = d[0] * 100 / 255.0
    private fun temp(d: IntArray) = d[0] - 40.0

    val adapterVoltage = Sensor(-1, "ATRV", "Napon (OBD utičnica)", "V", 0, true) { 0.0 }

    val all: List<Sensor> = listOf(
        Sensor(0x0C, "0C", "Obrtaji", "o/min", 2, true) { w(it) / 4.0 },
        Sensor(0x0B, "0B", "Pritisak usisa (MAP)", "kPa", 1, true) { it[0].toDouble() },
        Sensor(0x04, "04", "Opterećenje motora", "%", 1, true, ::pct),
        Sensor(0x10, "10", "Protok vazduha (MAF)", "g/s", 2, true) { w(it) / 100.0 },
        Sensor(0x49, "49", "Pedala gasa D", "%", 1, true, ::pct),
        Sensor(0x4A, "4A", "Pedala gasa E", "%", 1, true, ::pct),
        Sensor(0x11, "11", "Položaj leptira/gasa", "%", 1, true, ::pct),
        Sensor(0x0D, "0D", "Brzina", "km/h", 1, true) { it[0].toDouble() },
        Sensor(0x23, "23", "Pritisak goriva (rail)", "kPa", 2, true) { w(it) * 10.0 },
        Sensor(0x2C, "2C", "Zadati EGR", "%", 1, true, ::pct),
        Sensor(0x42, "42", "Napon (ECU)", "V", 2, true) { w(it) / 1000.0 },
        Sensor(0x05, "05", "Temperatura motora", "°C", 1, false, ::temp),
        Sensor(0x0F, "0F", "Temperatura usisa", "°C", 1, false, ::temp),
        Sensor(0x33, "33", "Atmosferski pritisak", "kPa", 1, false) { it[0].toDouble() },
        Sensor(0x46, "46", "Spoljna temperatura", "°C", 1, false, ::temp),
        Sensor(0x1F, "1F", "Vreme od paljenja", "s", 2, false) { w(it).toDouble() },
        Sensor(0x21, "21", "Pređeno sa lampicom", "km", 2, false) { w(it).toDouble() },
        Sensor(0x31, "31", "Pređeno od brisanja", "km", 2, false) { w(it).toDouble() },
    )

    private val byPid = all.associateBy { it.pid }

    fun of(pid: Int): Sensor? = byPid[pid]

    /** Chosen at first connection: what matters for a boost control fault, few enough to stay fast. */
    val defaultKeys = setOf("0C", "0B", "04", "10", "49", "11", "0D", "05", "33", "ATRV")

    fun name(pid: Int) = of(pid)?.name ?: when (pid) {
        0x01 -> "Status i broj grešaka"
        0x03 -> "Status goriva"
        0x13 -> "Lambda sonde"
        0x1C -> "OBD standard"
        0x30 -> "Zagrevanja od brisanja"
        0x41 -> "Status provera u ovoj vožnji"
        0x70 -> "Kontrola pritiska turbine (zadato/stvarno)"
        0x71 -> "VGT kontrola (zadato/stvarno)"
        else -> "(nije u tabeli)"
    }

    fun describe(pid: Int, d: IntArray): String {
        val s = of(pid)
        return when {
            s != null && d.size >= s.bytes -> "${format(s.decode(d))} ${s.unit}"
            pid == 0x01 && d.isNotEmpty() ->
                "lampica ${if (d[0] and 0x80 != 0) "UKLJUČENA" else "isključena"}, grešaka: ${d[0] and 0x7F}"
            else -> "sirovo " + d.joinToString("") { "%02X".format(it) }
        }
    }

    fun format(v: Double): String = when {
        v == Math.rint(v) -> "%d".format(v.toLong())
        kotlin.math.abs(v) >= 100 -> "%.0f".format(java.util.Locale.ROOT, v)
        else -> "%.1f".format(java.util.Locale.ROOT, v)
    }

    /** Bitmap answer to PID 00/20/40/...: the first bit is base+1. */
    fun decodeBitmap(base: Int, map: IntArray): Set<Int> =
        (0 until 32).filter { map[it / 8] and (0x80 shr (it % 8)) != 0 }.map { base + it + 1 }.filter { it <= 0xFF }.toSet()
}
