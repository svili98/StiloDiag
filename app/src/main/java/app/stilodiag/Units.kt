package app.stilodiag

import app.stilodiag.obd.Sensors
import java.util.Locale
import kotlin.math.abs

/** How pressures are shown. Logs and reports always stay in kPa, so old and new ones can be compared. */
enum class PressureUnit {
    Both, Kpa, Bar;

    val label: String get() = when (this) {
        Both -> "kPa + bar"
        Kpa -> "kPa"
        Bar -> "bar"
    }

    /** The unit next to the main number. */
    fun unit(unit: String) = if (unit == KPA && this == Bar) "bar" else unit

    /** The main number, also for the axis of a chart. */
    fun number(v: Double, unit: String) = if (unit == KPA && this == Bar) bar(v) else Sensors.format(v)

    /** The same in the other unit, when both are wanted. */
    fun extra(v: Double, unit: String): String? = if (unit == KPA && this == Both) "${bar(v)} bar" else null

    fun full(v: Double, unit: String) = "${number(v, unit)} ${unit(unit)}".trim() + (extra(v, unit)?.let { " ($it)" } ?: "")

    /** The units of a value in a list. */
    fun units(unit: String) = if (unit == KPA && this == Both) "kPa/bar" else unit(unit)

    companion object {
        const val KPA = "kPa"

        fun of(name: String?) = entries.firstOrNull { it.name == name } ?: Both

        private fun bar(kpa: Double) = (kpa / 100).let { (if (abs(it) >= 100) "%.0f" else "%.2f").format(Locale.ROOT, it) }
    }
}
