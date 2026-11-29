package app.stilodiag.data

import app.stilodiag.obd.Known
import java.io.File
import java.io.IOException
import java.util.Properties

/** One of the user's vehicles, with what has already been learned about it. */
data class Vehicle(
    val id: String,
    val name: String,
    /** ELM327 protocol digit that worked; known even if learning was cut short. */
    val protocol: Char? = null,
    /** Null until the vehicle has been read once. */
    val known: Known? = null,
    val learnedAt: String = "",
    val vin: String = "",
    /** Sensors the user does not want to follow. Everything the ECU offers is followed by default. */
    val hidden: Set<String> = emptySet(),
    /** Every fault code ever seen on it, also if cleared since. */
    val codesSeen: Set<String> = emptySet(),
    val fullReadAt: String = "",
    val fullReadFile: String = "",
) {
    /** Safe for a file name. */
    val slug: String
        get() = name.map { if (it.isLetterOrDigit() && it.code < 128) it else plain[it] ?: '-' }.joinToString("")
            .replace(Regex("-+"), "-").trim('-').take(24).ifEmpty { id }

    private companion object {
        val plain = mapOf('č' to 'c', 'ć' to 'c', 'š' to 's', 'ž' to 'z', 'đ' to 'd', 'Č' to 'C', 'Ć' to 'C', 'Š' to 'S', 'Ž' to 'Z', 'Đ' to 'D')
    }
}

/** One small text file per vehicle. */
class VehicleStore(private val dir: File) {
    fun all(): List<Vehicle> = dir.listFiles { f -> f.extension == "properties" }.orEmpty()
        .mapNotNull { runCatching { read(it) }.getOrNull() }.sortedBy { it.id.drop(1).toIntOrNull() ?: 0 }

    fun nextId(): String = "v" + ((dir.listFiles().orEmpty().mapNotNull { it.nameWithoutExtension.drop(1).toIntOrNull() }.maxOrNull() ?: 0) + 1)

    /** Written beside and renamed, so a crash cannot leave half a vehicle. */
    @Throws(IOException::class)
    fun save(v: Vehicle) {
        val p = Properties()
        fun put(key: String, value: String?) {
            if (!value.isNullOrEmpty()) p.setProperty(key, value)
        }
        put("name", v.name)
        put("protocol", v.protocol?.toString())
        put("learnedAt", v.learnedAt)
        put("vin", v.vin)
        put("hidden", v.hidden.joinToString(" "))
        put("codesSeen", v.codesSeen.joinToString(" "))
        put("fullReadAt", v.fullReadAt)
        put("fullReadFile", v.fullReadFile)
        v.known?.let { k ->
            put("k.protocol", k.protocolName)
            put("k.header", k.header)
            put("k.adapter", k.adapter)
            put("k.supported", k.supported.joinToString(" ") { "%02X".format(it) })
            put("k.samples", k.samples.entries.joinToString(" ") { (pid, d) -> "%02X=".format(pid) + d.joinToString("") { "%02X".format(it) } })
            put("k.blocks", k.blocks?.toString())
            put("k.suffix", k.suffix)
            put("k.calibration", k.calibration)
        }
        dir.mkdirs()
        val tmp = File(dir, "${v.id}.tmp")
        tmp.writer().use { p.store(it, null) }
        val target = File(dir, "${v.id}.properties")
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("rename")
        }
    }

    fun delete(id: String) {
        File(dir, "$id.properties").delete()
    }

    private fun read(f: File): Vehicle {
        val p = Properties().apply { f.reader().use { load(it) } }
        fun get(key: String) = p.getProperty(key, "")
        fun words(key: String) = get(key).split(' ').filter { it.isNotEmpty() }
        val known = if (get("k.supported").isEmpty()) null else Known(
            protocolName = get("k.protocol"),
            header = get("k.header"),
            adapter = get("k.adapter"),
            supported = words("k.supported").map { it.toInt(16) }.toSortedSet(),
            samples = words("k.samples").associate { s ->
                s.substringBefore('=').toInt(16) to s.substringAfter('=').chunked(2).map { it.toInt(16) }.toIntArray()
            },
            blocks = get("k.blocks").toBooleanStrictOrNull(),
            suffix = get("k.suffix"),
            calibration = get("k.calibration"),
        )
        return Vehicle(
            f.nameWithoutExtension, get("name"), get("protocol").firstOrNull(), known, get("learnedAt"), get("vin"),
            words("hidden").toSet(), words("codesSeen").toSet(), get("fullReadAt"), get("fullReadFile"),
        )
    }
}
