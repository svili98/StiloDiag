package app.stilodiag.obd

import app.stilodiag.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

enum class EventKind { Info, Baseline, NewFault, FreezeFrame, User }

/**
 * Polls the chosen sensors in a loop. The important ones every round; of the rest, two per round
 * and one slow one every 2 seconds. So following everything does not slow down what matters.
 */
class Monitor(
    private val session: ObdSession,
    private val sensors: () -> List<Sensor>,
    private val onSample: (Sensor, Double, String) -> Unit,
    private val onMiss: (Sensor, String) -> Unit,
    private val onEvent: (EventKind, String) -> Unit,
    private val onCodes: (Codes) -> Unit,
    private val checkCodes: () -> Boolean,
    private val codesEveryMs: Long = 10_000,
) {
    private fun now() = System.nanoTime() / 1_000_000

    /** Sensors of one PID, read with one request. */
    private class Group(val pid: Int, val sensors: List<Sensor>) {
        val rate = sensors.minOf { it.rate }
    }

    suspend fun run() {
        var known: Codes? = null
        var lastCodes = 0L
        var lastSlow = 0L
        var mediumIndex = 0
        var slowIndex = 0
        var deadRounds = 0
        var baro: Double? = null

        while (true) {
            currentCoroutineContext().ensureActive()
            val chosen = sensors()
            val boost = chosen.firstOrNull { it.pid == Sensors.boost.pid }
            val groups = chosen.filter { it.pid != Sensors.boost.pid }.groupBy { it.pid }.map { Group(it.key, it.value) }.toMutableList()
            // Boost is computed, so its two inputs are read even when they are not shown themselves.
            if (boost != null) for (pid in listOf(0x0B, 0x33))
                if (groups.none { it.pid == pid }) session.sensors.firstOrNull { it.pid == pid }?.let { groups += Group(pid, listOf(it)) }

            // The manufacturer block carries the same pressure sensor, finer; no need to read it twice as often.
            val hasBlock = groups.any { it.pid == Sensors.BLOCK + 0xA1 }
            fun rate(g: Group) = if (hasBlock && g.pid == 0x0B) Rate.Medium else g.rate
            val high = groups.filter { rate(it) == Rate.High }
            val medium = groups.filter { rate(it) == Rate.Medium }
            val low = groups.filter { it.rate == Rate.Low }
            val round = high.toMutableList()
            repeat(minOf(2, medium.size)) { round += medium[mediumIndex++ % medium.size] }
            val needBaro = boost != null && baro == null
            if (low.isNotEmpty() && (round.isEmpty() || lastSlow == 0L || now() - lastSlow > 2000 || needBaro)) {
                round += low.firstOrNull { needBaro && it.pid == 0x33 } ?: low[slowIndex++ % low.size]
                lastSlow = now()
            }

            var asked = 0
            var answered = 0
            for (g in round) {
                val results = session.read(g.pid, g.sensors)
                if (g.pid >= 0) {
                    asked++
                    if (results.any { it.second.value != null }) answered++
                }
                for ((s, r) in results) {
                    // Once the ECU is known to be silent, one event says it all.
                    if (r.value != null) onSample(s, r.value, r.raw)
                    else if (deadRounds < 3) onMiss(s, r.raw)
                    if (s.pid == 0x33 && r.value != null) baro = r.value
                    val b = baro
                    if (boost != null && s.pid == 0x0B && r.value != null && b != null)
                        onSample(boost, r.value - b, "")
                }
            }
            // Adapter voltage keeps answering with the ignition off, so it does not count here.
            if (asked > 0) {
                if (answered == 0) {
                    if (++deadRounds == 3) onEvent(EventKind.Info, tr("ECU ne odgovara"))
                } else {
                    if (deadRounds >= 3) onEvent(EventKind.Info, tr("ECU ponovo odgovara"))
                    deadRounds = 0
                }
            }

            if (checkCodes() && (known == null || now() - lastCodes > codesEveryMs)) {
                val c = session.readCodes()
                lastCodes = now()
                known = report(known, c)
                onCodes(c)
            }
            if (round.isEmpty() || deadRounds >= 3) delay(500)
        }
    }

    /** Compares with the last known lists. A missing answer never counts as "code disappeared". */
    private suspend fun report(old: Codes?, new: Codes): Codes {
        if (old == null) {
            onEvent(EventKind.Baseline, tr("Početno stanje - sačuvane: %s; pending: %s", ObdSession.show(new.stored), ObdSession.show(new.pending)))
            return new
        }
        var appeared = false
        fun diff(label: String, a: List<String>?, b: List<String>?) {
            if (b == null) return
            for (c in b - (a ?: emptyList()).toSet()) {
                appeared = true
                onEvent(EventKind.NewFault, tr("NOVA GREŠKA (%s): %s", label, c))
            }
            for (c in (a ?: emptyList()) - b.toSet()) onEvent(EventKind.Info, tr("Greška više nije prijavljena (%s): %s", label, c))
        }
        diff(tr("sačuvana"), old.stored, new.stored)
        diff("pending", old.pending, new.pending)
        if (appeared) {
            val ff = session.readFreezeFrame()
            onEvent(EventKind.FreezeFrame, tr("Freeze frame: %s ", ff.code ?: ff.note) + ff.values.joinToString("; ") { "${it.first}=${it.second}" })
        }
        return Codes(new.stored ?: old.stored, new.pending ?: old.pending, new.readAt)
    }
}
