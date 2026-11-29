package app.stilodiag.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.stilodiag.*
import app.stilodiag.obd.Dtc
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File
import java.text.SimpleDateFormat
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

private enum class Tab(val title: String, val icon: ImageVector) {
    Link("Veza", Icons.Default.Home),
    Codes("Greške", Icons.Default.Warning),
    Live("Praćenje", Icons.Default.PlayArrow),
    Logs("Logovi", Icons.Default.List),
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
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach {
                    NavigationBarItem(
                        selected = tab == it,
                        onClick = { tab = it },
                        icon = { Icon(it.icon, null) },
                        label = { Text(it.title) },
                    )
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).fillMaxSize()) {
            if (st.demo && st.conn != ConnState.Off) Banner("DEMO - izmišljeni podaci, nisu sa auta")
            st.busy?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            }
            when (tab) {
                Tab.Link -> LinkScreen(c, st)
                Tab.Codes -> CodesScreen(c, st)
                Tab.Live -> LiveScreen(c, st)
                Tab.Logs -> LogsScreen(c, st)
            }
        }
    }
}

@Composable
private fun Banner(text: String) = Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
    Text(text, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
    content = content,
)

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
private fun LinkScreen(c: Controller, st: AppState) = Page {
    var host by remember { mutableStateOf(c.host) }
    var port by remember { mutableStateOf(c.port.toString()) }
    val portNumber = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val off = st.conn == ConnState.Off

    Title("Veza sa adapterom")
    Text(st.status, style = MaterialTheme.typography.titleMedium)
    if (st.conn == ConnState.Connecting) LinearProgressIndicator(Modifier.fillMaxWidth())

    if (off) {
        OutlinedTextField(host, { host = it.trim() }, label = { Text("IP adresa") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            port, { port = it.trim() }, label = { Text("Port") }, singleLine = true, isError = portNumber == null,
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
            Muted("Izveštaj sadrži greške, freeze frame, sve što ECU podržava i sirovu komunikaciju. Pojavi se u Logovima.")
        }
        OutlinedButton(onClick = c::disconnect, Modifier.fillMaxWidth()) {
            Text(if (st.conn == ConnState.On) "Prekini vezu" else "Odustani")
        }
    }
    val context = LocalContext.current
    HorizontalDivider()
    OutlinedButton(onClick = { c.exportDiary()?.let { share(context, it) } }, Modifier.fillMaxWidth()) { Text("Pošalji dnevnik") }
    Muted("Dnevnik beleži povezivanje, komande i greške, i kad veza ne uspe. Ostaje na telefonu dok ga ne pošalješ.")
}

@Composable
private fun CodesScreen(c: Controller, st: AppState) = Page {
    var confirm by remember { mutableStateOf(false) }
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
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Obrisati greške iz ECU-a?") },
        text = {
            Text(
                "Brišu se sve greške motora i freeze frame, i to se ne može vratiti. " +
                    "Pre brisanja aplikacija sama sačuva izveštaj; ako to ne uspe, ne briše ništa.\n\n" +
                    "Motor mora biti ugašen, a kontakt uključen."
            )
        },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                c.clearCodes()
            }) { Text("Obriši", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Odustani") } },
    )
}

@Composable
private fun CodeList(title: String, codes: List<String>?) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold)
        when {
            codes == null -> Text("ECU nije odgovorio. To ne znači da nema grešaka.")
            codes.isEmpty() -> Text("Nema")
            else -> codes.forEach {
                Text(it, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.error)
                Muted(Dtc.text(it))
            }
        }
    }
}

@Composable
private fun LiveScreen(c: Controller, st: AppState) {
    val live by c.chart.collectAsStateWithLifecycle()
    var frozen by remember { mutableStateOf<ChartData?>(null) }
    var cursor by remember { mutableStateOf<Long?>(null) }
    var picking by remember { mutableStateOf(false) }
    val chart = frozen ?: live
    val view = LocalView.current
    DisposableEffect(st.monitoring) {
        view.keepScreenOn = st.monitoring
        onDispose { view.keepScreenOn = false }
    }
    // Recording works without the permission too; only the notification would be hidden.
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { c.startRecording() }
    val chosen = st.sensors.filter { it.key in st.chosen }
    val shownCursor = cursor?.takeIf { it >= chart.now - Controller.WINDOW_MS }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Spacer(Modifier.height(4.dp))
        if (st.conn == ConnState.Off) {
            Title("Praćenje")
            Muted("Prvo se poveži na kartici Veza.")
            return@Column
        }
        if (st.conn == ConnState.Connecting) Text(st.status, color = MaterialTheme.colorScheme.error)
        val ready = st.conn == ConnState.On && st.busy == null
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (st.monitoring)
                OutlinedButton(
                    onClick = {
                        frozen = null
                        c.stopMonitoring()
                    },
                    Modifier.weight(1f),
                ) { Text("Zaustavi") }
            else
                Button(
                    onClick = {
                        frozen = null
                        cursor = null
                        c.startMonitoring()
                    },
                    Modifier.weight(1f), enabled = ready && chosen.isNotEmpty(),
                ) { Text("Prati") }
            if (st.recording == null)
                Button(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else c.startRecording()
                    },
                    Modifier.weight(1f), enabled = ready && chosen.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text("Snimaj") }
            else
                Button(
                    onClick = c::stopRecording, Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text("Stop snimanja") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AssistChip(onClick = { picking = true }, label = { Text("Parametri (${chosen.size})") })
            if (st.monitoring) {
                FilterChip(
                    selected = frozen != null,
                    onClick = {
                        frozen = if (frozen == null) live else null
                        cursor = null
                    },
                    label = { Text("Pauza prikaza") },
                )
                AssistChip(onClick = c::mark, label = { Text("Označi") })
            }
        }
        if (st.monitoring) Muted(
            buildString {
                if (st.recording != null) append("Snima se, ${st.rows} redova · ")
                append("%.1f očitavanja/s · poslednjih 60 s".format(st.rate))
            }
        )
        LazyColumn(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            if (!st.monitoring && chart.series.isEmpty()) item {
                Muted("„Prati“ samo prikazuje vrednosti. „Snimaj“ ih i čuva u log, proverava greške na 10 s i radi sa ugašenim ekranom.")
            }
            if (chart.series.isNotEmpty()) items(chosen, key = { it.key }) { s ->
                SensorChart(s, chart.series[s.key] ?: emptyList(), chart.marks, chart.now, shownCursor) { cursor = it }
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
                        Modifier.fillMaxWidth().clickable { c.choose(s.key, s.key !in st.chosen) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(s.key in st.chosen, { c.choose(s.key, it) })
                        Text("${s.name} (${s.unit})")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { picking = false }) { Text("Gotovo") } },
    )
}

@Composable
private fun LogsScreen(c: Controller, st: AppState) {
    val context = LocalContext.current
    var toDelete by remember { mutableStateOf<File?>(null) }
    var toSave by remember { mutableStateOf<File?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val f = toSave
        toSave = null
        if (uri != null && f != null) {
            val r = runCatching {
                context.contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
            }
            c.say(if (r.isSuccess) "Sačuvano na telefon" else "Čuvanje nije uspelo: ${r.exceptionOrNull()?.message}")
        }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Title("Logovi") }
        item {
            Muted(
                if (st.files.isEmpty()) "Još nema snimaka. Snimi vožnju na kartici Praćenje ili napravi izveštaj na kartici Veza."
                else "WiFi adaptera nema internet. Za slanje se prvo prebaci na mobilnu mrežu ili drugi WiFi."
            )
        }
        items(st.files, key = { it.name }) { f ->
            val active = f == st.recording
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp)) {
                    Text(f.name, fontWeight = FontWeight.SemiBold)
                    Muted(
                        if (active) "Snimanje u toku"
                        else SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date(f.lastModified())) + " · ${(f.length() + 1023) / 1024} KB"
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { share(context, f) }, enabled = !active) {
                            Icon(Icons.Default.Share, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Podeli")
                        }
                        TextButton(
                            onClick = {
                                toSave = f
                                save.launch(f.name)
                            },
                            enabled = !active,
                        ) { Text("Sačuvaj na telefon") }
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { toDelete = f }, enabled = !active) { Icon(Icons.Default.Delete, "Obriši fajl") }
                    }
                }
            }
        }
    }
    toDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Obrisati fajl?") },
            text = { Text("${f.name} se trajno briše sa telefona.") },
            confirmButton = {
                TextButton(onClick = {
                    c.delete(f)
                    toDelete = null
                }) { Text("Obriši", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Odustani") } },
        )
    }
}

private fun share(context: Context, f: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
    val send = Intent(Intent.ACTION_SEND)
        .setType(if (f.extension == "csv") "text/csv" else "text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, f.name))
}
