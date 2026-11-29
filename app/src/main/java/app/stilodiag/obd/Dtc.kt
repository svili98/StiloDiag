package app.stilodiag.obd

import app.stilodiag.tr

object Dtc {
    fun decode(a: Int, b: Int): String = "%c%d%X%02X".format("PCBU"[a shr 6], (a shr 4) and 3, a and 0xF, b)

    /** "P0046" to its two bytes; null when it is not a code. */
    fun encode(code: String): Pair<Int, Int>? {
        if (!Regex("[PCBU][0-3][0-9A-F]{3}").matches(code)) return null
        val v = code.drop(1).toInt(16)
        return (("PCBU".indexOf(code[0]) shl 6) or (v shr 8)) to (v and 0xFF)
    }

    /** On CAN the first byte is the code count; on K-line the codes start at once, zero padded. */
    fun decodeList(data: IntArray, isCan: Boolean): List<String> {
        val d = if (isCan) data.drop(1) else data.toList()
        return d.chunked(2).filter { it.size == 2 && (it[0] != 0 || it[1] != 0) }.map { decode(it[0], it[1]) }
    }

    /** Generic (SAE) meanings. Manufacturer-specific codes (P1xxx) are deliberately not guessed. */
    internal val texts = mapOf(
        "P0045" to "Solenoid regulacije turbine: prekid u kolu",
        "P0046" to "Solenoid regulacije turbine: kolo van opsega / loš rad",
        "P0047" to "Solenoid regulacije turbine: nizak signal",
        "P0048" to "Solenoid regulacije turbine: visok signal",
        "P0087" to "Pritisak goriva prenizak",
        "P0088" to "Pritisak goriva previsok",
        "P0100" to "Protokomer (MAF): kvar u kolu",
        "P0101" to "Protokomer (MAF): van opsega",
        "P0102" to "Protokomer (MAF): nizak signal",
        "P0103" to "Protokomer (MAF): visok signal",
        "P0105" to "MAP senzor: kvar u kolu",
        "P0110" to "Senzor temperature usisa: kvar u kolu",
        "P0115" to "Senzor temperature motora: kvar u kolu",
        "P0190" to "Senzor pritiska goriva: kvar u kolu",
        "P0191" to "Senzor pritiska goriva: van opsega",
        "P0234" to "Turbina: previsok pritisak (overboost)",
        "P0235" to "Senzor pritiska turbine: kvar u kolu",
        "P0236" to "Senzor pritiska turbine: van opsega",
        "P0237" to "Senzor pritiska turbine: nizak signal",
        "P0238" to "Senzor pritiska turbine: visok signal",
        "P0243" to "Solenoid wastegate-a: kvar u kolu",
        "P0299" to "Turbina: prenizak pritisak (underboost)",
        "P0335" to "Senzor radilice: kvar u kolu",
        "P0340" to "Senzor bregaste: kvar u kolu",
        "P0380" to "Grejači: kvar u kolu",
        "P0401" to "EGR: nedovoljan protok",
        "P0403" to "EGR: kvar u kolu",
        "P0500" to "Senzor brzine: kvar",
        "P0560" to "Napon sistema: kvar",
        "P0562" to "Napon sistema: nizak",
        "P0563" to "Napon sistema: visok",
    )

    fun text(code: String): String = tr(texts[code] ?: "Opis nije u aplikaciji")
}
