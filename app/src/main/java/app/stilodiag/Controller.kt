package app.stilodiag

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import app.stilodiag.data.AppLog
import app.stilodiag.data.LogWriter
import app.stilodiag.data.WifiLink
import app.stilodiag.obd.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class ConnState { Off, Connecting, On }

/** [t] is in ms on the monotonic clock of [Controller.now]. */
class Point(val t: Long, val v: Double)
enum class MarkKind { Fault, User, Info }
class Mark(val t: Long, val text: String, val kind: MarkKind)

data class AppState(
    val conn: ConnState = ConnState.Off,
    val demo: Boolean = false,
    val status: String = "Nije povezano",
    /** True when [status] explains a failure, not just the current state. */
    val failed: Boolean = false,
    val adapter: String = "",
    val voltage: String = "",
    val protocol: String = "",
    val sensors: List<Sensor> = emptyList(),
    val chosen: Set<String> = emptySet(),
    val codes: Codes? = null,
    val freeze: FreezeFrame? = null,
    /** Text of a running one-off job (reading codes, report...), null when idle. */
    val busy: String? = null,
    val monitoring: Boolean = false,
    val recording: File? = null,
    /** [Controller.now] at the start of recording. */
    val recordingSince: Long = 0,
    /** New faults seen while recording; stay until the user dismisses them. */
    val alerts: List<String> = emptyList(),
    val rows: Int = 0,
    val rate: Double = 0.0,
    val message: String? = null,
    val files: List<File> = emptyList(),
)

data class ChartData(
    val now: Long = 0,
    val series: Map<String, List<Point>> = emptyMap(),
    val marks: List<Mark> = emptyList(),
)

/** Storage trouble, kept apart from IOException, which here means the adapter link broke. */
class StorageException(message: String, cause: Throwable) : Exception(message, cause)

class Controller(private val context: Context, private val log: AppLog) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val logDir = File(context.filesDir, "logs").apply { mkdirs() }

    private val _state = MutableStateFlow(
        AppState(chosen = prefs.getStringSet("chosen", null)?.toSet() ?: Sensors.defaultKeys)
    )
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _chart = MutableStateFlow(ChartData())
    val chart: StateFlow<ChartData> = _chart.asStateFlow()

    /** A paused copy of the charts; kept here so it survives rotation. */
    private val _frozen = MutableStateFlow<ChartData?>(null)
    val frozen: StateFlow<ChartData?> = _frozen.asStateFlow()

    var host: String
        get() = prefs.getString("host", "192.168.0.10")!!
        set(v) = prefs.edit { putString("host", v) }
    var port: Int
        get() = prefs.getInt("port", 35000)
        set(v) = prefs.edit { putInt("port", v) }

    @Volatile private var link: Link? = null
    @Volatile private var session: ObdSession? = null
    @Volatile private var writer: LogWriter? = null
    private var connectJob: Job? = null
    private var monitorJob: Job? = null

    init {
        refreshFiles()
    }

    // ---------- connection ----------

    fun connect(demo: Boolean) {
        if (_state.value.conn != ConnState.Off) return
        _state.update { it.copy(conn = ConnState.Connecting, demo = demo, failed = false, status = "Povezujem…") }
        log.line("Povezivanje: ${if (demo) "DEMO" else "$host:$port"}")
        connectJob = scope.launch {
            try {
                open(demo)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) return@launch // the user gave up; disconnect() takes care of the rest
                log.error("pri povezivanju", e)
                closeLink()
                _state.update { it.copy(conn = ConnState.Off, failed = true, status = e.message ?: "Povezivanje nije uspelo.") }
            }
        }
    }

    private suspend fun open(demo: Boolean) {
        closeLink()
        val l = if (demo) DemoLink(engineRunning = { _state.value.monitoring }) else WifiLink.open(context, host, port, log::line)
        link = l
        val s = ObdSession.open(Elm(l, ::onLine)) { msg -> _state.update { it.copy(status = msg) } }
        currentCoroutineContext().ensureActive()
        session = s
        log.line("Povezano: ${s.adapter}, ${s.protocol}, PID: ${s.supported.joinToString(" ") { "%02X".format(it) }}")
        _state.update {
            it.copy(
                conn = ConnState.On, failed = false, status = if (demo) "Povezano (DEMO)" else "Povezano",
                adapter = s.adapter, voltage = s.voltage, protocol = s.protocol, sensors = s.sensors,
            )
        }
    }

    /** Everything goes to the diary, except good answers while following values, which would flood it. */
    private fun onLine(text: String, ok: Boolean) {
        if (!ok || !_state.value.monitoring || _state.value.conn == ConnState.Connecting) log.line("  $text")
    }

    private fun closeLink() {
        session = null
        link?.close()
        link = null
    }

    fun disconnect() {
        log.line("Prekid na zahtev korisnika")
        scope.launch {
            stopRecording()
            monitorJob?.cancel()
            connectJob?.cancel()
            closeLink() // unblocks a pending read
            monitorJob?.join()
            connectJob?.join()
            closeLink() // in case a connection was just being made
            _state.update {
                it.copy(
                    conn = ConnState.Off, failed = false, status = "Nije povezano", monitoring = false, sensors = emptyList(),
                    codes = null, freeze = null, rate = 0.0,
                )
            }
        }
    }

    // ---------- one-off jobs ----------

    private fun job(text: String, block: suspend (ObdSession) -> Unit) {
        val s = session ?: return
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = text) }
        log.line(text)
        scope.launch {
            try {
                block(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: StorageException) {
                log.error("pri čuvanju fajla", e)
                say(e.message!!)
            } catch (e: Exception) {
                log.error("tokom posla: $text", e)
                say(e.message ?: "Greška u vezi.")
                // While monitoring, the monitor loop notices the broken link itself and reconnects.
                if (!_state.value.monitoring && session === s) {
                    closeLink()
                    _state.update { it.copy(conn = ConnState.Off, failed = true, status = e.message ?: "Veza je prekinuta.") }
                }
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    private fun progress(text: String) = _state.update { it.copy(busy = text) }

    fun readCodes() = job("Čitam greške…") { s ->
        val codes = s.readCodes()
        _state.update { it.copy(codes = codes) }
        progress("Čitam freeze frame…")
        val ff = s.readFreezeFrame()
        _state.update { it.copy(freeze = ff) }
    }

    fun makeReport() = job("Pravim izveštaj…") { s ->
        val f = saveReport(s, "izvestaj", full = true)
        say("Sačuvano: ${f.name}")
    }

    private suspend fun saveReport(s: ObdSession, kind: String, full: Boolean): File {
        val title = "StiloDiag ${BuildConfig.VERSION_NAME} - $kind" +
            if (_state.value.demo) " - DEMO, NIJE SA AUTA" else ""
        val text = s.buildReport(title, full, ::progress)
        val file = newFile(kind, "txt")
        try {
            file.writeText(text)
        } catch (e: IOException) {
            file.delete()
            throw StorageException("Fajl ne može da se sačuva (pun telefon?): ${e.message}", e)
        }
        refreshFiles()
        return file
    }

    /** Clearing also erases the freeze frame, so nothing is cleared unless the evidence was saved first. */
    fun clearCodes() = job("Čuvam izveštaj pre brisanja…") { s ->
        if (_state.value.monitoring) {
            say("Prvo zaustavi praćenje.")
            return@job
        }
        if (s.readCodes().stored == null) {
            say("ECU nije odgovorio na čitanje grešaka, pa brisanje nije pokušano.")
            return@job
        }
        val f = try {
            saveReport(s, "pre-brisanja", full = false)
        } catch (e: StorageException) {
            throw StorageException("Greške NISU obrisane. ${e.message}", e)
        } catch (e: IOException) {
            throw IOException("Izveštaj nije sačuvan, greške NISU obrisane. ${e.message}", e)
        }
        progress("Brišem greške…")
        when (val r = s.clearCodes()) {
            is ClearResult.Refused -> {
                log.line("Brisanje odbijeno: ${r.reason}")
                say(r.reason)
            }
            is ClearResult.Done -> {
                _state.update { it.copy(codes = r.after, freeze = null) }
                val left = r.after.stored
                say(
                    when {
                        left == null -> "ECU je potvrdio brisanje, ali posle toga ne odgovara na čitanje."
                        left.isEmpty() -> "Obrisano. Stanje pre brisanja: ${f.name}"
                        else -> "Posle brisanja i dalje stoji: ${left.joinToString(", ")}"
                    }
                )
            }
        }
    }

    // ---------- monitoring and recording ----------

    fun choose(key: String, on: Boolean) {
        _state.update { it.copy(chosen = if (on) it.chosen + key else it.chosen - key) }
        prefs.edit { putStringSet("chosen", _state.value.chosen) }
    }

    private val history = HashMap<String, ArrayDeque<Point>>()
    private val marks = ArrayDeque<Mark>()
    private val sampleTimes = ArrayDeque<Long>()
    private var lastPublish = 0L

    private fun resetHistory() = synchronized(history) {
        history.clear()
        marks.clear()
        sampleTimes.clear()
        _frozen.value = null
    }

    fun togglePause() {
        _frozen.value = if (_frozen.value == null) _chart.value else null
    }

    fun startMonitoring() {
        val st = _state.value
        if (session == null || st.monitoring || st.busy != null) return
        resetHistory()
        _state.update { it.copy(monitoring = true) }
        launchMonitor()
    }

    private fun launchMonitor() {
        val previous = monitorJob
        previous?.cancel()
        monitorJob = scope.launch {
            previous?.join()
            while (isActive) {
                try {
                    val s = session ?: throw IOException("Nema veze.")
                    Monitor(
                        s,
                        sensors = { _state.value.let { st -> s.sensors.filter { it.key in st.chosen } } },
                        onSample = ::onSample,
                        onMiss = { sensor, raw -> record { it.miss(sensor, raw) } },
                        onEvent = { onEvent(it) },
                        onCodes = { c -> _state.update { it.copy(codes = c) } },
                        checkCodes = { writer != null },
                    ).run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) break
                    log.error("tokom praćenja", e)
                    onEvent("Veza prekinuta: ${e.message}")
                    reconnect()
                }
            }
        }
    }

    private suspend fun reconnect() {
        var waitMs = 2000L
        while (true) {
            closeLink()
            _state.update { it.copy(conn = ConnState.Connecting, status = "Veza prekinuta, ponovo povezujem…", rate = 0.0) }
            delay(waitMs)
            try {
                open(_state.value.demo)
                onEvent("Veza ponovo uspostavljena")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                log.error("pri ponovnom povezivanju", e)
                onEvent("Ponovno povezivanje nije uspelo: ${e.message}", mark = false)
                waitMs = (waitMs * 2).coerceAtMost(10_000)
            }
        }
    }

    fun stopMonitoring() {
        if (_state.value.conn == ConnState.Connecting) {
            disconnect() // stopped in the middle of reconnecting: there is no link to fall back to
            return
        }
        stopRecording()
        monitorJob?.cancel()
        _frozen.value = null
        _state.update { it.copy(monitoring = false, rate = 0.0) }
    }

    private fun onSample(s: Sensor, v: Double, raw: String) {
        record { it.sample(s, v, raw) }
        val t = now()
        synchronized(history) {
            val q = history.getOrPut(s.key) { ArrayDeque() }
            q.addLast(Point(t, v))
            while (q.first().t < t - WINDOW_MS - 20_000) q.removeFirst()
            sampleTimes.addLast(t)
            while (sampleTimes.first() < t - 5000) sampleTimes.removeFirst()
            if (t - lastPublish >= 200) {
                lastPublish = t
                publish(t)
            }
        }
    }

    /** Call with the history lock held. */
    private fun publish(t: Long) {
        while (marks.isNotEmpty() && marks.first().t < t - WINDOW_MS) marks.removeFirst()
        _chart.value = ChartData(t, history.mapValues { it.value.toList() }, marks.toList())
        val span = (t - sampleTimes.first()).coerceAtLeast(1000)
        _state.update { it.copy(rate = sampleTimes.size * 1000.0 / span, rows = writer?.rows ?: 0) }
    }

    /** A full phone must not look like a broken link: recording stops, following goes on. */
    private fun record(write: (LogWriter) -> Unit) {
        val w = writer ?: return
        try {
            write(w)
        } catch (e: IOException) {
            log.error("pri upisu u ${w.file.name}", e)
            endRecording(w, "Snimanje je prekinuto, log ne može da se upiše (pun telefon?). Ranije snimljeno je u ${w.file.name}.")
        }
    }

    private fun onEvent(text: String, mark: Boolean = true) {
        log.line("Događaj: $text")
        record { it.event(text) }
        val fault = text.startsWith("NOVA GREŠKA")
        if (fault) {
            val clock = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
            _state.update { it.copy(alerts = it.alerts + "${if (it.demo) "DEMO: " else ""}$text, u $clock") }
        }
        val kind = if (fault) MarkKind.Fault else if (text.startsWith("OZNAKA")) MarkKind.User else MarkKind.Info
        // Bookkeeping events go to the log only; a line on the chart means something happened.
        if (!mark || text.startsWith("Početno stanje") || text.startsWith("Freeze frame")) return
        synchronized(history) { marks.addLast(Mark(now(), text, kind)) }
    }

    fun mark() {
        onEvent("OZNAKA korisnika")
        say("Označeno")
    }

    fun startRecording() {
        val s = session ?: return
        val st = _state.value
        if (writer != null || st.busy != null) return
        val file = newFile("log", "csv")
        val w = try {
            LogWriter(
                file,
                listOf(
                    "app" to "StiloDiag ${BuildConfig.VERSION_NAME}",
                    "source" to if (st.demo) "DEMO - izmišljeni podaci, NIJE SA AUTA" else "ELM327 WiFi",
                    "start" to LocalDateTime.now().toString(),
                    "adapter" to s.adapter,
                    "protocol" to s.protocol,
                    "supported_pids" to s.supported.joinToString(" ") { "%02X".format(it) },
                    "chosen" to st.sensors.filter { it.key in st.chosen }.joinToString(" ") { it.key },
                    "note" to "Greske se proveravaju na oko 10 s, a ECU ih moze upisati i kasnije nego sto su nastale.",
                ),
            )
        } catch (e: IOException) {
            log.error("pri otvaranju loga", e)
            say("Log ne može da se otvori: ${e.message}")
            return
        }
        writer = w
        if (!st.monitoring) resetHistory()
        _state.update { it.copy(recording = file, recordingSince = now(), rows = 0, monitoring = true) }
        launchMonitor() // a fresh monitor writes the starting state of the codes into this log
        ContextCompat.startForegroundService(context, Intent(context, RecordingService::class.java))
        refreshFiles()
    }

    fun stopRecording() {
        record { it.event("Kraj snimanja") }
        val w = writer ?: return
        endRecording(w, "Sačuvano: ${w.file.name}")
    }

    private fun endRecording(w: LogWriter, message: String) {
        var text = message
        writer = null
        try {
            w.close()
        } catch (e: IOException) {
            log.error("pri zatvaranju ${w.file.name}", e)
            if (text.startsWith("Sačuvano")) text = "Kraj loga ${w.file.name} možda nije sačuvan: ${e.message}"
        }
        log.line(text)
        _state.update { it.copy(recording = null) }
        context.stopService(Intent(context, RecordingService::class.java))
        refreshFiles()
        say(text)
    }

    // ---------- files ----------

    private fun newFile(kind: String, ext: String): File {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        return File(logDir, "${if (_state.value.demo) "DEMO-" else ""}$kind-$stamp.$ext")
    }

    private fun refreshFiles() {
        val list = logDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        _state.update { it.copy(files = list) }
    }

    /** A copy to share, made fresh each time. Null when it could not be made. */
    fun exportDiary(): File? = try {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        File(dir, "dnevnik-$stamp.txt").also { log.exportTo(it) }
    } catch (e: IOException) {
        say("Dnevnik ne može da se pripremi: ${e.message}")
        null
    }

    fun delete(f: File) {
        if (f == _state.value.recording) return
        f.delete()
        refreshFiles()
    }

    fun dismissAlerts() = _state.update { it.copy(alerts = emptyList()) }
    fun say(text: String) = _state.update { it.copy(message = text) }
    fun messageShown() = _state.update { it.copy(message = null) }

    companion object {
        const val WINDOW_MS = 60_000L
        fun now() = System.nanoTime() / 1_000_000
    }
}
