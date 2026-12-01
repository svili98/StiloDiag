package app.stilodiag

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import app.stilodiag.data.AdapterNetwork
import app.stilodiag.data.AppLog
import app.stilodiag.data.LogWriter
import app.stilodiag.data.Vehicle
import app.stilodiag.data.VehicleStore
import app.stilodiag.obd.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class ConnState { Off, Connecting, On }

/** What the rest of the phone uses for internet right now. */
enum class Internet { Mobile, Wifi, None }

/** [t] is in ms on the monotonic clock of [Controller.now]. */
class Point(val t: Long, val v: Double)
enum class MarkKind { Fault, User, Info }
class Mark(val t: Long, val text: String, val kind: MarkKind)

data class AppState(
    val conn: ConnState = ConnState.Off,
    val demo: Boolean = false,
    val status: String = tr("Nije povezano"),
    /** True when [status] explains a failure, not just the current state. */
    val failed: Boolean = false,
    /** Clearing waits for the user to confirm this situation (engine running, car moving). */
    val clearSituation: String? = null,
    val internet: Internet = Internet.None,
    /** The adapter's WiFi was joined by the app, next to mobile data. */
    val viaApp: Boolean = false,
    val address: String = "",
    /** Reconnecting no longer opens the network picker by itself; the user may ask for it. */
    val canRetryNetwork: Boolean = false,
    val adapter: String = "",
    val voltage: String = "",
    val protocol: String = "",
    val sensors: List<Sensor> = emptyList(),
    val vehicles: List<Vehicle> = emptyList(),
    val vehicle: Vehicle? = null,
    /** The connected car does not look like [vehicle]; the user has to decide. */
    val mismatch: String? = null,
    /** "", "sr" or "en"; empty follows the phone. */
    val language: String = "",
    val pressure: PressureUnit = PressureUnit.Both,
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
) {
    val hidden: Set<String> get() = vehicle?.hidden ?: emptySet()
    val followed: List<Sensor> get() = sensors.filter { it.key !in hidden }
}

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
        AppState(language = prefs.getString("language", "")!!, pressure = PressureUnit.of(prefs.getString("pressure", null)))
    )
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val store = VehicleStore(File(context.filesDir, "vehicles"))

    private val _chart = MutableStateFlow(ChartData())
    val chart: StateFlow<ChartData> = _chart.asStateFlow()

    /** A paused copy of the charts; kept here so it survives rotation. */
    private val _frozen = MutableStateFlow<ChartData?>(null)
    val frozen: StateFlow<ChartData?> = _frozen.asStateFlow()

    // Advanced settings; nobody has to touch them when the search works.
    var manual: Boolean
        get() = prefs.getBoolean("manual", false)
        set(v) = prefs.edit { putBoolean("manual", v) }
    var host: String
        get() = prefs.getString("host", "192.168.0.10")!!
        set(v) = prefs.edit { putString("host", v) }
    var port: Int
        get() = prefs.getInt("port", AdapterSearch.PORT)
        set(v) = prefs.edit { putInt("port", v) }
    var ssid: String
        get() = prefs.getString("ssid", "")!!
        set(v) = prefs.edit { putString("ssid", v) }
    var password: String
        get() = prefs.getString("password", "")!!
        set(v) = prefs.edit { putString("password", v) }

    /**
     * Join through the app first. On by default: a WiFi without internet joined in the settings gets
     * dropped by some phones after a few seconds (seen on Xiaomi), one joined by the app does not.
     */
    var alwaysViaApp: Boolean
        get() = prefs.getBoolean("viaApp", true)
        set(v) = prefs.edit { putBoolean("viaApp", v) }
    /** Manufacturer blocks (commanded boost, solenoid duty) on ECUs where they are known. */
    var fiatBlocks: Boolean
        get() = prefs.getBoolean("fiat", true)
        set(v) = prefs.edit { putBoolean("fiat", v) }
    private var lastHost: String?
        get() = prefs.getString("lastHost", null)
        set(v) = prefs.edit { putString("lastHost", v) }

    @Volatile private var net: AdapterNetwork? = null

    /** How many more times Android's network picker may pop up by itself during one outage. */
    @Volatile private var asksLeft = 0
    @Volatile private var link: Link? = null
    @Volatile private var session: ObdSession? = null
    @Volatile private var writer: LogWriter? = null
    private var connectJob: Job? = null
    private var monitorJob: Job? = null

    init {
        loadVehicles()
        refreshFiles()
        watchInternet()
    }

    // ---------- vehicles ----------

    private fun loadVehicles() {
        if (store.all().isEmpty()) {
            // First start, or an update from a version that knew one car only.
            val protocol = prefs.getString("protocol", null)?.firstOrNull()?.takeIf { it in "123456789A" }
            saveVehicle(Vehicle("v1", tr("Vozilo 1"), protocol, hidden = prefs.getStringSet("hidden", null)?.toSet() ?: emptySet()))
        }
        showVehicles()
    }

    private fun showVehicles() {
        val list = store.all()
        val id = prefs.getString("vehicle", null)
        _state.update { it.copy(vehicles = list, vehicle = list.firstOrNull { v -> v.id == id } ?: list.firstOrNull()) }
    }

    private fun saveVehicle(v: Vehicle) {
        try {
            store.save(v)
        } catch (e: IOException) {
            log.error("pri čuvanju vozila", e)
            say(tr("Podaci o vozilu ne mogu da se sačuvaju: %s", e.message))
        }
    }

    /** Changes the current vehicle and remembers it. */
    private fun updateVehicle(change: (Vehicle) -> Vehicle) {
        val v = _state.value.vehicle ?: return
        val changed = change(v)
        if (changed == v) return
        saveVehicle(changed)
        _state.update { st -> st.copy(vehicle = changed, vehicles = st.vehicles.map { if (it.id == changed.id) changed else it }) }
    }

    fun selectVehicle(id: String) {
        if (_state.value.conn != ConnState.Off) return
        prefs.edit { putString("vehicle", id) }
        showVehicles()
    }

    fun addVehicle(name: String) {
        if (_state.value.conn != ConnState.Off || name.isBlank()) return
        val v = Vehicle(store.nextId(), name.trim())
        saveVehicle(v)
        selectVehicle(v.id)
    }

    fun renameVehicle(name: String) {
        if (name.isNotBlank()) updateVehicle { it.copy(name = name.trim()) }
    }

    /** Its logs stay. */
    fun deleteVehicle() {
        val st = _state.value
        if (st.conn != ConnState.Off || st.vehicles.size < 2) return
        st.vehicle?.let { store.delete(it.id) }
        showVehicles()
    }

    fun setLanguage(code: String) {
        prefs.edit { putString("language", code) }
        Lang.set(code)
        _state.update { it.copy(language = code, status = if (it.conn == ConnState.Off && !it.failed) tr("Nije povezano") else it.status) }
    }

    fun setPressure(unit: PressureUnit) {
        prefs.edit { putString("pressure", unit.name) }
        _state.update { it.copy(pressure = unit) }
    }

    fun dismissMismatch() = _state.update { it.copy(mismatch = null) }

    private fun watchInternet() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) = set(
                when {
                    !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> Internet.None
                    c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Internet.Mobile
                    else -> Internet.Wifi
                }
            )

            override fun onLost(network: Network) = set(Internet.None)

            private fun set(i: Internet) {
                if (_state.value.internet == i) return
                _state.update { it.copy(internet = i) }
                log.line("Internet telefona: $i")
            }
        })
    }

    // ---------- connection ----------

    /** [relearn]: read the vehicle again instead of using what is remembered about it. */
    fun connect(demo: Boolean, relearn: Boolean = false) {
        if (_state.value.conn != ConnState.Off) return
        _state.update { it.copy(conn = ConnState.Connecting, demo = demo, failed = false, mismatch = null, status = tr("Povezujem…")) }
        log.line("Povezivanje: ${if (demo) "DEMO" else if (manual) "ručno $host:$port" else "automatski"}, ${_state.value.vehicle?.id}${if (relearn) " ponovo" else ""}, internet: ${_state.value.internet}")
        connectJob = scope.launch {
            try {
                open(demo, prompt = true, relearn = relearn)
            } catch (e: CancellationException) {
                throw e
            } catch (e: VehicleMismatchException) {
                log.line("Drugo vozilo? ${e.message}")
                closeLink()
                releaseNet()
                _state.update { it.copy(conn = ConnState.Off, failed = false, status = tr("Nije povezano"), mismatch = e.message) }
            } catch (e: Exception) {
                if (!isActive) return@launch // the user gave up; disconnect() takes care of the rest
                log.error("pri povezivanju", e)
                closeLink()
                releaseNet()
                _state.update { it.copy(conn = ConnState.Off, failed = true, status = e.message ?: tr("Povezivanje nije uspelo.")) }
            }
        }
    }

    /** [prompt]: the user pressed Connect. Otherwise this is a reconnect, which must not pester. */
    private suspend fun open(demo: Boolean, prompt: Boolean, relearn: Boolean = false) {
        closeLink()
        val l = if (demo) DemoLink(engineRunning = { _state.value.monitoring }) else openAdapter(prompt)
        link = l
        currentCoroutineContext().ensureActive()
        net?.onLost = {
            log.line("WiFi adaptera je nestao")
            l.close() // unblocks a pending read
            // With nothing running, nobody else would notice.
            val st = _state.value
            if (st.conn == ConnState.On && !st.monitoring && st.busy == null && link === l) {
                closeLink()
                releaseNet()
                _state.update { it.copy(conn = ConnState.Off, failed = true, status = WIFI_GONE) }
            }
        }
        val s = ObdSession.open(
            Elm(l, ::onLine), protocols(prompt, relearn), fiatBlocks,
            remembered = if (demo || relearn) null else _state.value.vehicle?.known,
            reconnecting = !prompt,
            onProtocol = { p -> if (!demo && p in "123456789A") updateVehicle { it.copy(protocol = p) } },
        ) { msg -> _state.update { it.copy(status = msg) } }
        currentCoroutineContext().ensureActive()
        session = s
        if (net?.viaApp == true) asksLeft = 2
        if (!demo) remember(s, relearn)
        log.line("Povezano: ${s.adapter}, ${s.protocol}, PID: ${s.supported.joinToString(" ") { "%02X".format(it) }}")
        _state.update {
            it.copy(
                conn = ConnState.On, failed = false, status = if (demo) tr("Povezano (DEMO)") else tr("Povezano"),
                viaApp = !demo && net?.viaApp == true, canRetryNetwork = false,
                adapter = s.adapter, voltage = s.voltage, protocol = s.protocol, sensors = s.sensors,
            )
        }
    }

    private fun remember(s: ObdSession, relearn: Boolean) {
        val before = _state.value.vehicle?.known
        if (s.fromMemory) {
            // Small things may have been filled in: another adapter, manufacturer blocks tried for the first time.
            if (before == null || before.adapter != s.known.adapter || before.blocks != s.known.blocks) updateVehicle { it.copy(known = s.known) }
            return
        }
        updateVehicle { it.copy(known = s.known, learnedAt = stamp()) }
        if (!relearn || before == null) return
        val old = Sensors.available(before.supported, before.samples, true, before.blocks == true).map { it.key }.toSet()
        val new = s.sensors.map { it.key }.toSet()
        say(
            if (old == new) tr("Vozilo je ponovo očitano, nema promena.")
            else tr("Vozilo je ponovo očitano. Novo: %s, nestalo: %s.", (new - old).size, (old - new).size)
        )
    }

    private fun stamp() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))

    /** Reads the current vehicle again; the user has confirmed. */
    fun relearn() {
        if (_state.value.monitoring || _state.value.busy != null) return
        scope.launch {
            disconnectNow()
            connect(demo = false, relearn = true)
        }
    }

    private fun protocols(prompt: Boolean, relearn: Boolean): String {
        val known = if (_state.value.demo) null else _state.value.vehicle?.protocol?.toString()
        return when {
            known == null -> ObdSession.SEARCH_ALL
            !prompt -> known // reconnecting, perhaps while driving: no searching
            relearn -> (known + ObdSession.SEARCH_ALL).toList().distinct().joinToString("")
            else -> (known + ObdSession.K_LINE).toList().distinct().joinToString("")
        }
    }

    private suspend fun openAdapter(prompt: Boolean): Link {
        net?.takeIf { !it.lost }?.let { n ->
            find(n)?.let { return it }
            // Keep the network: the adapter may only be restarting, and asking again would bother the user.
            if (n.viaApp) throw IOException(tr("WiFi adaptera je tu, ali adapter ne odgovara."))
        }
        releaseNet()
        var homeWifi = false
        var joined = false
        val canAsk = Build.VERSION.SDK_INT >= 29
        val appFirst = canAsk && prompt && alwaysViaApp
        if (appFirst) askForNetwork()?.let { return it }
        // When reconnecting, a WiFi the phone rejoined by itself is the quietest way back.
        status(tr("Tražim WiFi…"))
        AdapterNetwork.joined(context)?.let { n ->
            net = n
            joined = true
            homeWifi = n.hasInternet
            // Reconnecting goes on for a long time, so it must not keep knocking on a home router.
            val stranger = !prompt && n.hasInternet && !manual && lastHost !in n.routers()
            log.line("WiFi na koji je telefon povezan: ${describe(n)}${if (stranger) ", nije adapter" else ""}")
            if (!stranger) find(n)?.let { return it }
            releaseNet()
        }
        if (canAsk && !appFirst && (prompt || asksLeft > 0)) {
            if (!prompt) asksLeft--
            askForNetwork()?.let { return it }
        }
        throw IOException(
            when {
                appFirst || (canAsk && prompt) -> tr("WiFi adaptera nije izabran ili nije pronađen. Proveri da je kontakt uključen. ") +
                    tr("Ako ime mreže ne sadrži „OBD“, upiši ga pod Napredno.")
                !joined -> tr("Telefon nije povezan na WiFi adaptera.")
                homeWifi -> tr("Ovo izgleda kao kućni WiFi, jer ima internet. Poveži se na WiFi adaptera.")
                else -> tr("Adapter nije pronađen na ovom WiFi-ju. Proveri kontakt i da je Car Scanner ugašen.")
            }
        )
    }

    /** Null when the user picked nothing or nothing was found. */
    @androidx.annotation.RequiresApi(29)
    private suspend fun askForNetwork(): Link? {
        if (!context.getSystemService(WifiManager::class.java).isWifiEnabled)
            throw IOException(tr("WiFi na telefonu je isključen. Uključi ga i pokušaj ponovo."))
        status(tr("Izaberi mrežu adaptera u prozoru koji otvara Android…"))
        log.line("Tražim od Androida WiFi adaptera (${if (ssid.isEmpty()) "ime sadrži OBD" else "ime zadato"})")
        val n = AdapterNetwork.ask(context, ssid, password) ?: return null
        net = n
        log.line("WiFi dobijen kroz aplikaciju: ${describe(n)}")
        find(n)?.let { return it }
        releaseNet()
        throw IOException(tr("Povezan si na WiFi, ali na njemu nema ELM327 adaptera. Ako znaš adresu, upiši je pod Napredno."))
    }

    private fun describe(n: AdapterNetwork) =
        "adresa ${n.subnets().joinToString { "${it.first}/${it.second}" }}, ruter ${n.routers().joinToString()}, internet ${if (n.hasInternet) tr("da") else tr("ne")}"

    /** The link is kept open: some adapters do not accept a second connection right away. */
    private suspend fun find(n: AdapterNetwork): Link? {
        val places = if (manual) listOf(host to port)
        else AdapterSearch.candidates(lastHost, n.routers(), n.subnets()).map { it to AdapterSearch.PORT }
        if (places.isEmpty()) log.line("Nema adresa za probu na ovoj mreži")
        for ((h, p) in places) {
            currentCoroutineContext().ensureActive()
            status(tr("Tražim adapter na %s…", h))
            var l: Link? = null
            try {
                l = n.dial(h, p, if (manual) 6000 else 2000)
                if (AdapterSearch.answersLikeElm(l)) {
                    log.line("Adapter pronađen: $h:$p")
                    lastHost = h
                    _state.update { it.copy(address = "$h:$p") }
                    return l
                }
                log.line("$h:$p se javlja, ali ne kao ELM327")
            } catch (e: IOException) {
                log.line("$h:$p: ${e.message}")
            }
            l?.close()
        }
        return null
    }

    private fun explain(e: Exception) = when {
        net?.lost == true -> WIFI_GONE
        e is SocketException -> tr("Veza sa adapterom je prekinuta.")
        else -> e.message ?: tr("Greška u vezi.")
    }

    private fun status(text: String) = _state.update { it.copy(status = text) }

    /** The user asks for the network picker again after the automatic attempts were used up. */
    fun retryNetwork() {
        asksLeft = 1
        _state.update { it.copy(canRetryNetwork = false) }
    }

    private fun releaseNet() {
        net?.release()
        net = null
    }

    /** Leaves the adapter's WiFi as joined in the settings and joins it again next to mobile data. */
    fun switchToBoth() {
        if (_state.value.monitoring || _state.value.busy != null) return
        alwaysViaApp = true
        scope.launch {
            disconnectNow()
            connect(demo = false)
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
        scope.launch { disconnectNow() }
    }

    private suspend fun disconnectNow() {
        asksLeft = 0
        stopRecording()
        monitorJob?.cancel()
        connectJob?.cancel()
        closeLink() // unblocks a pending read
        monitorJob?.join()
        connectJob?.join()
        closeLink() // in case a connection was just being made
        releaseNet()
        _state.update {
            it.copy(
                conn = ConnState.Off, failed = false, status = tr("Nije povezano"), monitoring = false, sensors = emptyList(),
                codes = null, freeze = null, rate = 0.0, viaApp = false, canRetryNetwork = false, clearSituation = null,
            )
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
            } catch (e: RefusedException) {
                log.line("Odbijeno: ${e.message}")
                say(e.message!!)
            } catch (e: Exception) {
                log.error("tokom posla: $text", e)
                val text = explain(e)
                say(text)
                // While monitoring, the monitor loop notices the broken link itself and reconnects.
                if (!_state.value.monitoring && session === s) {
                    closeLink()
                    releaseNet()
                    _state.update { it.copy(conn = ConnState.Off, failed = true, status = text) }
                }
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    private fun progress(text: String) = _state.update { it.copy(busy = text) }

    fun cancelClear() = _state.update { it.copy(clearSituation = null) }

    fun readCodes() = job(tr("Čitam greške…")) { s ->
        val codes = s.readCodes()
        sawCodes(codes)
        progress(tr("Čitam freeze frame…"))
        val ff = s.readFreezeFrame()
        _state.update { it.copy(freeze = ff) }
    }

    private fun sawCodes(c: Codes) {
        _state.update { it.copy(codes = c) }
        if (!_state.value.demo) updateVehicle { it.copy(codesSeen = it.codesSeen + c.stored.orEmpty() + c.pending.orEmpty()) }
    }

    fun makeReport() = job(tr("Pravim izveštaj…")) { s ->
        val f = saveReport(s, "izvestaj", full = true)
        say(tr("Sačuvano: %s", f.name))
    }

    /** Everything the ECU tells, saved for later study; see [ObdSession.readEverything]. */
    fun readEverything(memory: Boolean) = job(tr("Čitam sve iz ECU-a…")) { s ->
        if (_state.value.monitoring) {
            say(tr("Prvo zaustavi praćenje."))
            return@job
        }
        val v = _state.value.vehicle
        val demo = _state.value.demo
        val title = "VehicleDiag ${BuildConfig.VERSION_NAME} - ecu-sve" + if (demo) tr(" - DEMO, NIJE SA AUTA") else " - ${v?.name}"
        var vin = ""
        val f = saveText("ecu-sve", s.readEverything(title, v?.codesSeen.orEmpty(), memory, { vin = it }, ::progress))
        if (!demo) updateVehicle { it.copy(fullReadAt = stamp(), fullReadFile = f.name, vin = vin.ifEmpty { it.vin }) }
        say(tr("Sačuvano: %s", f.name))
    }

    private suspend fun saveReport(s: ObdSession, kind: String, full: Boolean): File {
        val title = "VehicleDiag ${BuildConfig.VERSION_NAME} - $kind" +
            if (_state.value.demo) tr(" - DEMO, NIJE SA AUTA") else " - ${_state.value.vehicle?.name}"
        return saveText(kind, s.buildReport(title, full, ::progress))
    }

    private fun saveText(kind: String, text: String): File {
        val file = newFile(kind, "txt")
        try {
            file.writeText(text)
        } catch (e: IOException) {
            file.delete()
            throw StorageException(tr("Fajl ne može da se sačuva (pun telefon?): %s", e.message), e)
        }
        refreshFiles()
        return file
    }

    /** Clearing also erases the freeze frame, so nothing is cleared unless the evidence was saved first. */
    fun clearCodes(confirmed: Boolean = false) = job(tr("Proveravam stanje pre brisanja…")) { s ->
        val situation = s.clearSituation()
        _state.update { it.copy(clearSituation = if (confirmed) null else situation) }
        if (situation != null && !confirmed) return@job
        progress(tr("Čuvam izveštaj pre brisanja…"))
        if (s.readCodes().stored == null) {
            say(tr("ECU nije odgovorio na čitanje grešaka, pa brisanje nije pokušano."))
            return@job
        }
        val f = try {
            saveReport(s, "pre-brisanja", full = false)
        } catch (e: StorageException) {
            throw StorageException(tr("Greške NISU obrisane. %s", e.message), e)
        } catch (e: IOException) {
            throw IOException(tr("Izveštaj nije sačuvan, greške NISU obrisane. %s", e.message), e)
        }
        progress(tr("Brišem greške…"))
        onEvent(tr("Brisanje grešaka na zahtev korisnika. %s", situation ?: tr("Motor ne radi.")))
        when (val r = s.clearCodes(confirmed = confirmed)) {
            is ClearResult.NeedsConfirm -> _state.update { it.copy(clearSituation = r.situation) }
            is ClearResult.Refused -> {
                onEvent(tr("Brisanje nije uspelo: %s", r.reason))
                say(r.reason)
            }
            is ClearResult.Done -> {
                sawCodes(r.after)
                _state.update { it.copy(freeze = null) }
                val left = r.after.stored
                say(
                    when {
                        left == null -> tr("ECU je potvrdio brisanje, ali posle toga ne odgovara na čitanje.")
                        left.isEmpty() -> tr("Obrisano. Stanje pre brisanja: %s", f.name)
                        else -> tr("Posle brisanja i dalje stoji: %s", left.joinToString(", "))
                    }
                )
            }
        }
    }

    // ---------- monitoring and recording ----------

    fun choose(key: String, on: Boolean) = hide { if (on) it.hidden - key else it.hidden + key }
    fun followAll() = hide { st -> st.hidden - st.sensors.map { it.key }.toSet() }
    fun followTurbo() = hide { st -> st.hidden + st.sensors.map { it.key } - Sensors.turboKeys }

    private fun hide(change: (AppState) -> Set<String>) {
        updateVehicle { it.copy(hidden = change(_state.value)) }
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
                    val s = session ?: throw IOException(tr("Nema veze."))
                    Monitor(
                        s,
                        sensors = { _state.value.hidden.let { h -> s.sensors.filter { it.key !in h } } },
                        onSample = ::onSample,
                        onMiss = { sensor, raw -> record { it.miss(sensor, raw) } },
                        onEvent = { kind, text -> onEvent(text, kind) },
                        onCodes = ::sawCodes,
                        checkCodes = { writer != null },
                    ).run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) break
                    log.error("tokom praćenja", e)
                    onEvent(tr("Veza prekinuta: %s", explain(e)))
                    if (!reconnect()) break
                }
            }
        }
    }

    /** False when it gave up: without a recording there is nothing to lose, so it does not go on forever. */
    private suspend fun reconnect(): Boolean {
        var waitMs = 2000L
        var tries = 0
        while (true) {
            closeLink()
            _state.update { it.copy(conn = ConnState.Connecting, status = tr("Veza prekinuta, ponovo povezujem…"), rate = 0.0) }
            delay(waitMs)
            try {
                open(_state.value.demo, prompt = false)
                onEvent(tr("Veza ponovo uspostavljena"))
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                log.error("pri ponovnom povezivanju", e)
                onEvent(tr("Ponovno povezivanje nije uspelo: %s", e.message), mark = false)
                if (!_state.value.demo && Build.VERSION.SDK_INT >= 29 && asksLeft == 0) _state.update { it.copy(canRetryNetwork = true) }
                if (writer == null && ++tries >= 4) {
                    closeLink()
                    releaseNet()
                    _state.update {
                        it.copy(
                            conn = ConnState.Off, failed = true, monitoring = false, rate = 0.0, viaApp = false, canRetryNetwork = false,
                            status = tr("Veza sa adapterom je izgubljena. %s", e.message),
                        )
                    }
                    return false
                }
                waitMs = (waitMs * 2).coerceAtMost(if (writer == null) 10_000 else 30_000)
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
            endRecording(w, tr("Snimanje je prekinuto, log ne može da se upiše (pun telefon?). Ranije snimljeno je u %s.", w.file.name))
        }
    }

    private fun onEvent(text: String, kind: EventKind = EventKind.Info, mark: Boolean = true) {
        log.line("Događaj: $text")
        record { it.event(text) }
        val fault = kind == EventKind.NewFault
        if (fault) {
            val clock = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
            _state.update { it.copy(alerts = it.alerts + "${if (it.demo) tr("DEMO: ") else ""}${text}, u ${clock}") }
        }
        val line = if (fault) MarkKind.Fault else if (kind == EventKind.User) MarkKind.User else MarkKind.Info
        // Bookkeeping events go to the log only; a line on the chart means something happened.
        if (!mark || kind == EventKind.Baseline || kind == EventKind.FreezeFrame) return
        synchronized(history) { marks.addLast(Mark(now(), text, line)) }
    }

    fun mark() {
        onEvent(tr("OZNAKA korisnika"), EventKind.User)
        say(tr("Označeno"))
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
                    "app" to "VehicleDiag ${BuildConfig.VERSION_NAME}",
                    "vehicle" to if (st.demo) "DEMO" else st.vehicle?.name.orEmpty(),
                    "source" to if (st.demo) tr("DEMO - izmišljeni podaci, NIJE SA AUTA") else "ELM327 WiFi",
                    "start" to LocalDateTime.now().toString(),
                    "adapter" to s.adapter,
                    "protocol" to s.protocol,
                    "supported_pids" to s.supported.joinToString(" ") { "%02X".format(it) },
                    "chosen" to st.followed.joinToString(" ") { it.key },
                    "note" to tr("Greške se proveravaju na oko 10 s, a ECU ih može upisati i kasnije nego što su nastale."),
                ),
            )
        } catch (e: IOException) {
            log.error("pri otvaranju loga", e)
            say(tr("Log ne može da se otvori: %s", e.message))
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
        record { it.event(tr("Kraj snimanja")) }
        val w = writer ?: return
        endRecording(w, tr("Sačuvano: %s", w.file.name))
    }

    private fun endRecording(w: LogWriter, message: String) {
        var text = message
        writer = null
        try {
            w.close()
        } catch (e: IOException) {
            log.error("pri zatvaranju ${w.file.name}", e)
            if (text.startsWith(tr("Sačuvano"))) text = tr("Kraj loga %s možda nije sačuvan: %s", w.file.name, e.message)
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
        val v = _state.value.vehicle
        if (_state.value.demo || v == null) return File(logDir, "DEMO-$kind-$stamp.$ext")
        return File(File(logDir, v.id).apply { mkdirs() }, "${v.slug}-$kind-$stamp.$ext")
    }

    private fun refreshFiles() {
        val list = logDir.walk().filter { it.isFile }.sortedByDescending { it.lastModified() }.toList()
        _state.update { it.copy(files = list) }
    }

    /** Id of the vehicle a log belongs to; null for demo logs and those from before there were vehicles. */
    fun vehicleOf(f: File): String? = f.parentFile?.name?.takeIf { f.parentFile != logDir }

    /** A copy to share, made fresh each time. Null when it could not be made. */
    fun exportDiary(): File? = try {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        File(dir, "dnevnik-$stamp.txt").also { log.exportTo(it) }
    } catch (e: IOException) {
        say(tr("Dnevnik ne može da se pripremi: %s", e.message))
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
        private val WIFI_GONE get() = tr("WiFi adaptera je nestao. Proveri kontakt i poveži se ponovo.")
        fun now() = System.nanoTime() / 1_000_000

        private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

        /** The time of day of a moment given by [now]. */
        fun clockOf(t: Long): String = LocalDateTime.now().plusNanos((t - now()) * 1_000_000).format(clock)
    }
}
