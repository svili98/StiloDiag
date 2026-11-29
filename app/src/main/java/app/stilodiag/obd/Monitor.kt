package app.stilodiag.obd

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Polls the chosen sensors in a loop. Fast ones every round, slow ones one per 2 seconds. */
class Monitor(
    private val session: ObdSession,
    private val sensors: () -> List<Sensor>,
    private val onSample: (Sensor, Double, String) -> Unit,
    private val onMiss: (Sensor, String) -> Unit,
    private val onEvent: (String) -> Unit,
    private val onCodes: (Codes) -> Unit,
    private val checkCodes: () -> Boolean,
    private val codesEveryMs: Long = 10_000,
) {
    private fun now() = System.nanoTime() / 1_000_000

    suspend fun run() {
        var known: Codes? = null
        var lastCodes = 0L
        var lastSlow = 0L
        var slowIndex = 0
        var deadRounds = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val chosen = sensors()
            val (fast, slow) = chosen.partition { it.fast }
            val round = fast.toMutableList()
            if (slow.isNotEmpty() && (fast.isEmpty() || lastSlow == 0L || now() - lastSlow > 2000)) {
                round += slow[slowIndex++ % slow.size]
                lastSlow = now()
            }

            var asked = 0
            var answered = 0
            for (s in round) {
                val r = session.read(s)
                if (s.pid >= 0) {
                    asked++
                    if (r.value != null) answered++
                }
                // Once the ECU is known to be silent, one event says it all.
                if (r.value != null) onSample(s, r.value, r.raw)
                else if (deadRounds < 3) onMiss(s, r.raw)
            }
            // Adapter voltage keeps answering with the ignition off, so it does not count here.
            if (asked > 0) {
                if (answered == 0) {
                    if (++deadRounds == 3) onEvent("ECU ne odgovara")
                } else {
                    if (deadRounds >= 3) onEvent("ECU ponovo odgovara")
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
            onEvent("Početno stanje - sačuvane: ${ObdSession.show(new.stored)}; pending: ${ObdSession.show(new.pending)}")
            return new
        }
        var appeared = false
        fun diff(label: String, a: List<String>?, b: List<String>?) {
            if (b == null) return
            for (c in b - (a ?: emptyList()).toSet()) {
                appeared = true
                onEvent("NOVA GREŠKA ($label): $c")
            }
            for (c in (a ?: emptyList()) - b.toSet()) onEvent("Greška više nije prijavljena ($label): $c")
        }
        diff("sačuvana", old.stored, new.stored)
        diff("pending", old.pending, new.pending)
        if (appeared) {
            val ff = session.readFreezeFrame()
            onEvent("Freeze frame: ${ff.code ?: ff.note} " + ff.values.joinToString("; ") { "${it.first}=${it.second}" })
        }
        return Codes(new.stored ?: old.stored, new.pending ?: old.pending, new.readAt)
    }
}
