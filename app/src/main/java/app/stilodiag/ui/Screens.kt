package app.stilodiag.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.stilodiag.*
import app.stilodiag.R
import app.stilodiag.obd.Dtc
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File
import java.text.SimpleDateFormat
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

private enum class Tab(val title: String) { Link("Veza"), Codes("Greške"), Live("Praćenje"), Logs("Logovi") }

@Composable
private fun Tab.icon(): Painter = when (this) {
    Tab.Link -> painterResource(R.drawable.ic_wifi)
    Tab.Codes -> rememberVectorPainter(Icons.Default.Build)
    Tab.Live -> painterResource(R.drawable.ic_stat)
    Tab.Logs -> rememberVectorPainter(Icons.AutoMirrored.Filled.List)
}

@Composable
fun AppScreen(c: Controller) {
    val st by c.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(Tab.Link) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(c) {
        c.state.map { it.message }.distinctUntilChanged().collectLatest {
            if (it != null) {
                snackbar.showSnackbar(it, duration = SnackbarDuration.Long, withDismissAction = true)
                c.messageShown()
            }
        }
    }
    val codeCount = (st.codes?.stored.orEmpty() + st.codes?.pending.orEmpty()).distinct().size
    BoxWithConstraints {
        // A bottom bar would eat a third of a phone held sideways.
        val rail = maxWidth >= 600.dp
        val short = maxHeight < 480.dp
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                if (!rail) NavigationBar {
                    Tab.entries.forEach {
                        NavigationBarItem(
                            selected = tab == it,
                            onClick = { tab = it },
                            icon = { TabIcon(it, codeCount) },
                            label = { TabLabel(it) },
                        )
                    }
                }
            },
        ) { pad ->
            Row(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()) {
                if (rail) NavigationRail(Modifier.verticalScroll(rememberScrollState()), windowInsets = WindowInsets(0)) {
                    Tab.entries.forEach {
                        NavigationRailItem(
                            selected = tab == it,
                            onClick = { tab = it },
                            icon = { TabIcon(it, codeCount) },
                            label = { TabLabel(it) },
                        )
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Bars(c, st, short, open = { tab = it })
                    when (tab) {
                        Tab.Link -> LinkScreen(c, st)
                        Tab.Codes -> CodesScreen(c, st)
                        Tab.Live -> LiveScreen(c, st, short)
                        Tab.Logs -> LogsScreen(c, st)
                    }
                }
            }
        }
    }
}

@Composable
private fun TabIcon(tab: Tab, codeCount: Int) = BadgedBox(
    badge = { if (tab == Tab.Codes && codeCount > 0) Badge { Text("$codeCount") } },
) { Icon(tab.icon(), null, Modifier.size(24.dp)) }

/** Four fixed-width slots: very large fonts would break the words, so the label stops growing at 130 %. */
@Composable
private fun TabLabel(tab: Tab) {
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale.coerceAtMost(1.3f))) {
        Text(tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** What must be visible on every tab: demo, recording, new faults, running job. */
@Composable
private fun Bars(c: Controller, st: AppState, short: Boolean, open: (Tab) -> Unit) {
    if (st.demo && st.conn != ConnState.Off) Banner("DEMO - izmišljeni podaci, nisu sa auta")
    if (st.recording != null) {
        var now by remember { mutableLongStateOf(Controller.now()) }
        LaunchedEffect(st.recordingSince) {
            while (true) {
                now = Controller.now()
                delay(500)
            }
        }
        val s = ((now - st.recordingSince) / 1000).coerceAtLeast(0)
        val time = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
        Surface(
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.clickable(onClickLabel = "Otvori praćenje", role = Role.Button) { open(Tab.Live) },
        ) {
            Text(
                "● Snima se $time" + if (st.conn == ConnState.Connecting) " · veza prekinuta, ponovo povezujem" else " · ${st.rows} redova",
                Modifier.fillMaxWidth().heightIn(min = if (short) 32.dp else 48.dp).wrapContentHeight().padding(horizontal = 16.dp),
                style = MaterialTheme.typography.titleSmall,
            )
        }
    }
    if (st.alerts.isNotEmpty()) Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Warning, null)
            Column(
                Modifier.weight(1f).clickable(onClickLabel = "Otvori greške") { open(Tab.Codes) }.padding(12.dp)
            ) {
                // Only the latest few, so a flood of codes cannot push everything else off the screen.
                st.alerts.takeLast(3).forEach { Text(it, style = MaterialTheme.typography.titleSmall) }
                if (st.alerts.size > 3) Text("i još ${st.alerts.size - 3}, sve je u logu", style = MaterialTheme.typography.bodySmall)
            }
            IconButton(onClick = c::dismissAlerts) { Icon(Icons.Default.Close, "Zatvori obaveštenje o grešci") }
        }
    }
    st.busy?.let {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Banner(text: String) = Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
    Text(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
}

/** Single column, kept to a readable width on wide screens. */
@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) = Box(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter,
) {
    Column(
        Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)

@Composable
private fun Muted(text: String) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Field(label: String, value: String) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    Text(value, Modifier.weight(1.4f), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Confirm(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = {
        TextButton(onClick = {
            onDismiss()
            onConfirm()
        }) { Text(action, color = MaterialTheme.colorScheme.error) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Odustani") } },
)

@Composable
private fun LinkScreen(c: Controller, st: AppState) = Page {
    var host by rememberSaveable { mutableStateOf(c.host) }
    var port by rememberSaveable { mutableStateOf(c.port.toString()) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val portNumber = port.toIntOrNull()?.takeIf { it in 1..65535 }

    Title("Veza sa adapterom")
    if (st.failed) Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.Warning, "Greška")
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(st.status, style = MaterialTheme.typography.titleSmall)
                Text("Detalji su u dnevniku, dole je dugme da ga pošalješ.", style = MaterialTheme.typography.bodySmall)
            }
        }
    } else Text(st.status, style = MaterialTheme.typography.titleMedium)
    if (st.conn == ConnState.Connecting) LinearProgressIndicator(Modifier.fillMaxWidth())

    if (st.conn == ConnState.Off) {
        OutlinedTextField(host, { host = it.trim() }, label = { Text("IP adresa") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            port, { port = it.trim() }, label = { Text("Port") }, singleLine = true, isError = portNumber == null,
            supportingText = if (portNumber == null) ({ Text("Broj od 1 do 65535") }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                c.host = host
                c.port = portNumber!!
                c.connect(demo = false)
            },
            enabled = host.isNotEmpty() && portNumber != null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Poveži") }
        OutlinedButton(onClick = { c.connect(demo = true) }, Modifier.fillMaxWidth()) { Text("Demo bez auta") }
        Muted("Pre povezivanja: uključi kontakt, poveži telefon na WiFi adaptera i ugasi Car Scanner.")
    } else {
        if (st.conn == ConnState.On) {
            Field("Adapter", st.adapter)
            Field("Napon (utičnica)", st.voltage)
            Field("Protokol", st.protocol)
            Field("Dostupno za praćenje", "${st.sensors.size} parametara")
            Button(onClick = c::makeReport, enabled = st.busy == null && !st.monitoring, modifier = Modifier.fillMaxWidth()) {
                Text("Napravi izveštaj o autu")
            }
            Muted(
                if (st.monitoring) "Izveštaj je moguć kad se zaustavi praćenje."
                else "Izveštaj sadrži greške, freeze frame, sve što ECU podržava i sirovu komunikaciju. Pojavi se u Logovima."
            )
        }
        OutlinedButton(onClick = { if (st.recording != null) confirm = true else c.disconnect() }, Modifier.fillMaxWidth()) {
            Text(if (st.conn == ConnState.On) "Prekini vezu" else "Odustani")
        }
    }
    val context = LocalContext.current
    HorizontalDivider()
    OutlinedButton(onClick = { c.exportDiary()?.let { share(context, it) } }, Modifier.fillMaxWidth()) { Text("Pošalji dnevnik") }
    Muted("Dnevnik beleži povezivanje, komande i greške, i kad veza ne uspe. Ostaje na telefonu dok ga ne pošalješ.")

    if (confirm) Confirm(
        "Snimanje je u toku", "Prekid veze završava snimanje. Do sada snimljeno ostaje u Logovima.", "Prekini",
        onDismiss = { confirm = false }, onConfirm = c::disconnect,
    )
}

@Composable
private fun CodesScreen(c: Controller, st: AppState) = Page {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val ready = st.conn == ConnState.On && st.busy == null
    Title("Greške")
    Button(onClick = c::readCodes, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("Pročitaj greške") }
    if (st.conn != ConnState.On) Muted("Prvo se poveži na kartici Veza.")

    st.codes?.let { codes ->
        Muted("Pročitano u ${codes.readAt.format(DateTimeFormatter.ofPattern("HH:mm:ss"))}")
        CodeList("Sačuvane", codes.stored)
        CodeList("Na čekanju (pending)", codes.pending)
    }
    st.freeze?.let { ff ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Freeze frame: ${ff.code ?: ff.note}", fontWeight = FontWeight.SemiBold)
                if (ff.values.isNotEmpty()) Muted("Stanje koje je ECU sačuvao uz grešku:")
                ff.values.forEach { Field(it.first, it.second) }
            }
        }
    }
    if (st.codes != null) {
        OutlinedButton(
            onClick = { confirm = true },
            enabled = ready && !st.monitoring,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Obriši greške") }
        if (st.monitoring) Muted("Brisanje je moguće kad se zaustavi praćenje.")
    }
    // The dialog survives rotation, so it must not outlive the connection it was opened for.
    if (confirm && ready && !st.monitoring) Confirm(
        "Obrisati greške iz ECU-a?",
        "Brišu se sve greške motora i freeze frame, i to se ne može vratiti. " +
            "Pre brisanja aplikacija sama sačuva izveštaj; ako to ne uspe, ne briše ništa.\n\n" +
            "Motor mora biti ugašen, a kontakt uključen.",
        "Obriši",
        onDismiss = { confirm = false }, onConfirm = c::clearCodes,
    )
    LaunchedEffect(ready, st.monitoring) { if (!ready || st.monitoring) confirm = false }
}

@Composable
private fun CodeList(title: String, codes: List<String>?) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold)
        when {
            codes == null -> Text("ECU nije odgovorio. To ne znači da nema grešaka.")
            codes.isEmpty() -> Text("Nema")
            else -> codes.forEach {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error)
                    Text(it, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.error)
                }
                Muted(Dtc.text(it))
            }
        }
    }
}

@Composable
private fun LiveScreen(c: Controller, st: AppState, short: Boolean) {
    val live by c.chart.collectAsStateWithLifecycle()
    val frozen by c.frozen.collectAsStateWithLifecycle()
    var cursor by rememberSaveable { mutableStateOf<Long?>(null) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val chart = frozen ?: live
    val view = LocalView.current
    DisposableEffect(st.monitoring) {
        view.keepScreenOn = st.monitoring
        onDispose { view.keepScreenOn = false }
    }
    val chosen = st.sensors.filter { it.key in st.chosen }
    val shownCursor = cursor?.takeIf { it >= chart.now - Controller.WINDOW_MS }

    if (st.conn == ConnState.Off) {
        Page {
            Title("Praćenje")
            Muted("Prvo se poveži na kartici Veza.")
        }
        return
    }
    val header: @Composable () -> Unit = {
        LiveHeader(c, st, chart, canStart = st.conn == ConnState.On && st.busy == null && chosen.isNotEmpty(), chosen.size, frozen != null, { picking = true }) { cursor = null }
    }
    // With little room, the controls scroll away with the charts instead of covering them.
    val scrollHeader = short || LocalDensity.current.fontScale > 1.5f
    Column(Modifier.fillMaxSize()) {
        if (!scrollHeader) Box(Modifier.padding(horizontal = 16.dp)) { header() }
        LazyVerticalGrid(
            GridCells.Adaptive(300.dp),
            Modifier.weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (scrollHeader) item(span = { GridItemSpan(maxLineSpan) }) { header() }
            if (!st.monitoring && chart.series.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Muted("„Prati“ samo prikazuje vrednosti. „Snimaj“ ih i čuva u log, proverava greške na 10 s i radi sa ugašenim ekranom.")
            }
            if (chart.series.isNotEmpty()) items(chosen, key = { it.key }) { s ->
                SensorChart(s, chart.series[s.key] ?: emptyList(), chart.marks, chart.now, shownCursor, frozen != null) { cursor = it }
            }
        }
    }
    if (picking) AlertDialog(
        onDismissRequest = { picking = false },
        title = { Text("Parametri") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Muted("Manje parametara znači češće očitavanje.")
                st.sensors.forEach { s ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(s.key in st.chosen, role = Role.Checkbox) { c.choose(s.key, it) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(s.key in st.chosen, null)
                        Text("${s.name} (${s.unit})")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { picking = false }) { Text("Gotovo") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveHeader(
    c: Controller, st: AppState, chart: ChartData, canStart: Boolean, chosen: Int, paused: Boolean,
    onPick: () -> Unit, onRestart: () -> Unit,
) {
    // Recording works without the permission too; only the notification would be hidden.
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { c.startRecording() }
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (st.conn == ConnState.Connecting) Text(st.status, color = MaterialTheme.colorScheme.error)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (st.recording != null) {
                // One stop button only: while recording, nothing next to it can end the recording by mistake.
                Button(onClick = c::stopRecording) { Text("Završi snimanje") }
            } else {
                Button(
                    onClick = {
                        onRestart()
                        if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else c.startRecording()
                    },
                    enabled = canStart,
                ) { Text("Snimaj") }
                if (st.monitoring) OutlinedButton(onClick = c::stopMonitoring) { Text("Zaustavi praćenje") }
                else OutlinedButton(
                    onClick = {
                        onRestart()
                        c.startMonitoring()
                    },
                    enabled = canStart,
                ) { Text("Samo prati") }
            }
            AssistChip(onClick = onPick, label = { Text("Parametri ($chosen)") })
            if (st.monitoring) {
                FilterChip(
                    selected = paused,
                    onClick = {
                        onRestart()
                        c.togglePause()
                    },
                    label = { Text("Pauza prikaza") },
                )
                AssistChip(onClick = c::mark, label = { Text("Označi") })
            }
        }
        if (st.monitoring) Muted("%.1f očitavanja/s".format(st.rate) + if (paused) " · prikaz pauziran" else "")
        val kinds = chart.marks.map { it.kind }.toSet()
        if (kinds.isNotEmpty()) MarkLegend(kinds)
        Spacer(Modifier.height(4.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogsScreen(c: Controller, st: AppState) {
    val context = LocalContext.current
    // Names, not files: they must survive rotation, also while the system's save screen is open.
    var toDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var toSave by rememberSaveable { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val f = c.state.value.files.firstOrNull { it.name == toSave }
        toSave = null
        if (uri != null) c.say(copyOut(context, f, uri))
    }
    LazyVerticalGrid(
        GridCells.Adaptive(300.dp),
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { Title("Logovi") }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Muted(
                if (st.files.isEmpty()) "Još nema snimaka. Snimi vožnju na kartici Praćenje ili napravi izveštaj na kartici Veza."
                else "WiFi adaptera nema internet. Za slanje se prvo prebaci na mobilnu mrežu ili drugi WiFi."
            )
        }
        items(st.files, key = { it.name }) { f ->
            val active = f == st.recording
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
                    Text(f.name, fontWeight = FontWeight.SemiBold)
                    Muted(
                        if (active) "Snimanje u toku"
                        else SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date(f.lastModified())) + " · ${(f.length() + 1023) / 1024} KB"
                    )
                    if (!active) FlowRow(itemVerticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { share(context, f) }) {
                            Icon(Icons.Default.Share, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Podeli")
                        }
                        TextButton(onClick = {
                            toSave = f.name
                            save.launch(f.name)
                        }) { Text("Sačuvaj na telefon") }
                        IconButton(onClick = { toDelete = f.name }) { Icon(Icons.Default.Delete, "Obriši fajl ${f.name}") }
                    }
                }
            }
        }
    }
    st.files.firstOrNull { it.name == toDelete }?.let { f ->
        Confirm(
            "Obrisati fajl?", "${f.name} se trajno briše sa telefona.", "Obriši",
            onDismiss = { toDelete = null }, onConfirm = { c.delete(f) },
        )
    }
}

/** The save screen has already created an empty document; it must not be left behind looking like a real one. */
private fun copyOut(context: Context, f: File?, target: Uri): String {
    val r = runCatching {
        requireNotNull(f) { "fajl više ne postoji" }
        val copied = context.contentResolver.openOutputStream(target)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        check(copied == f.length()) { "kopirano $copied od ${f.length()} bajtova" }
    }
    if (r.isSuccess) return "Sačuvano na telefon"
    runCatching { DocumentsContract.deleteDocument(context.contentResolver, target) }
    return "Čuvanje nije uspelo: ${r.exceptionOrNull()?.message}"
}

private fun share(context: Context, f: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
    val send = Intent(Intent.ACTION_SEND)
        .setType(if (f.extension == "csv") "text/csv" else "text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, f.name))
}
