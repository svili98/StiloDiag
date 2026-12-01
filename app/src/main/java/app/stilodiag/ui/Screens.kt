package app.stilodiag.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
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

private enum class Tab { Link, Codes, Live, Logs }

private val Tab.title
    get() = when (this) {
        Tab.Link -> tr("Veza")
        Tab.Codes -> tr("Greške")
        Tab.Live -> tr("Praćenje")
        Tab.Logs -> tr("Logovi")
    }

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
    key(st.language) { AppContent(c, st, tab, { tab = it }, snackbar) }
}

@Composable
private fun AppContent(c: Controller, st: AppState, tab: Tab, onTab: (Tab) -> Unit, snackbar: SnackbarHostState) {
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
                            onClick = { onTab(it) },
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
                            onClick = { onTab(it) },
                            icon = { TabIcon(it, codeCount) },
                            label = { TabLabel(it) },
                        )
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Bars(c, st, short, open = onTab)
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
    if (st.demo && st.conn != ConnState.Off) Banner(tr("DEMO - izmišljeni podaci, nisu sa auta"))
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
            modifier = Modifier.clickable(onClickLabel = tr("Otvori praćenje"), role = Role.Button) { open(Tab.Live) },
        ) {
            Text(
                tr("● Snima se %s (od %s)", time, Controller.clockOf(st.recordingSince)) + if (st.conn == ConnState.Connecting) tr(" · veza prekinuta, ponovo povezujem") else tr(" · %s redova", st.rows),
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
                Modifier.weight(1f).clickable(onClickLabel = tr("Otvori greške")) { open(Tab.Codes) }.padding(12.dp)
            ) {
                // Only the latest few, so a flood of codes cannot push everything else off the screen.
                st.alerts.takeLast(3).forEach { Text(it, style = MaterialTheme.typography.titleSmall) }
                if (st.alerts.size > 3) Text(tr("i još %s, sve je u logu", st.alerts.size - 3), style = MaterialTheme.typography.bodySmall)
            }
            IconButton(onClick = c::dismissAlerts) { Icon(Icons.Default.Close, tr("Zatvori obaveštenje o grešci")) }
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
    dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Odustani")) } },
)

@Composable
private fun LinkScreen(c: Controller, st: AppState) = Page {
    val context = LocalContext.current
    val form = rememberAdvancedForm(c)
    var confirm by rememberSaveable { mutableStateOf(false) }
    var confirmScan by rememberSaveable { mutableStateOf(false) }
    var confirmRelearn by rememberSaveable { mutableStateOf(false) }

    VehicleCard(c, st)
    Title(tr("Veza sa adapterom"))
    if (st.failed) Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.Warning, tr("Greška"))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(st.status, style = MaterialTheme.typography.titleSmall)
                Text(tr("Detalji su u dnevniku, dole je dugme da ga pošalješ."), style = MaterialTheme.typography.bodySmall)
            }
        }
    } else Text(st.status, style = MaterialTheme.typography.titleMedium)
    if (st.conn == ConnState.Connecting) LinearProgressIndicator(Modifier.fillMaxWidth())

    if (st.conn == ConnState.Off) {
        Step(1, tr("Uključi kontakt. Ugasi Car Scanner ako je pokrenut."))
        if (Build.VERSION.SDK_INT >= 29) {
            Step(2, tr("Uključi WiFi na telefonu. Mobilni podaci mogu da ostanu uključeni."))
            Step(3, tr("Klikni Poveži. Ako Android ponudi mreže, izaberi onu od adaptera."))
        } else {
            Step(2, tr("U WiFi podešavanjima poveži telefon na mrežu adaptera."))
            Step(3, tr("Klikni Poveži."))
        }
        Button(
            onClick = {
                form.save(c)
                c.connect(demo = false)
            },
            enabled = form.valid,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text(tr("Poveži"), style = MaterialTheme.typography.titleMedium) }
        OutlinedButton(onClick = { c.connect(demo = true) }, Modifier.fillMaxWidth()) { Text(tr("Demo bez auta")) }
        TextButton(onClick = { openSettings(context, Settings.ACTION_WIFI_SETTINGS) }) { Text(tr("Otvori WiFi podešavanja")) }
        Advanced(form)
    } else {
        if (st.conn == ConnState.On) {
            Field(tr("Internet"), internetText(st))
            if (!st.demo && st.internet == Internet.None) NoInternet(c, st)
            if (!st.demo) Field(tr("Adresa adaptera"), st.address)
            Field(tr("Adapter"), st.adapter)
            Field(tr("Napon (utičnica)"), st.voltage)
            Field(tr("Protokol"), st.protocol)
            Field(tr("Dostupno za praćenje"), tr("%s parametara", st.sensors.size))
            if (!st.demo) st.vehicle?.let { v -> if (v.learnedAt.isNotEmpty()) Field(tr("Vozilo očitano"), v.learnedAt) }
            Field(tr("Pritisak: zadato/stvarno"), if (st.sensors.any { it.key == "A1.z" }) tr("dostupno (Fiat)") else if (st.sensors.any { it.key == "70.z" }) tr("dostupno") else tr("ECU ne daje standardno"))
            Field(tr("Aktuator turbine"), if (st.sensors.any { it.key == "A1.d" }) tr("rad solenoida (Fiat)") else if (st.sensors.any { it.key == "71.s" }) tr("dostupno") else tr("ECU ne daje standardno"))
            Button(onClick = c::makeReport, enabled = st.busy == null && !st.monitoring, modifier = Modifier.fillMaxWidth()) {
                Text(tr("Napravi izveštaj o autu"))
            }
            Muted(
                if (st.monitoring) tr("Izveštaj je moguć kad se zaustavi praćenje.")
                else tr("Izveštaj sadrži greške, freeze frame, sve što ECU podržava i sirovu komunikaciju. Pojavi se u Logovima.")
            )
        }
        if (st.conn == ConnState.On) {
            if (!st.demo) {
                OutlinedButton(onClick = { confirmRelearn = true }, Modifier.fillMaxWidth(), enabled = st.busy == null && !st.monitoring) {
                    Text(tr("Očitaj vozilo ponovo"))
                }
                Muted(tr("Aplikacija pamti šta vozilo nudi i ne čita to svaki put. Ponovo ima smisla posle zamene ECU-a ili softvera."))
            }
            OutlinedButton(onClick = { confirmScan = true }, Modifier.fillMaxWidth(), enabled = st.busy == null && !st.monitoring) {
                Text(tr("Pročitaj sve iz ECU-a"))
            }
            Muted(tr("Čita sve što ECU hoće da kaže, standardno i Fiat, i čuva u Logove. Samo čita, oko 5 minuta, parkiran."))
        }
        OutlinedButton(onClick = { if (st.recording != null) confirm = true else c.disconnect() }, Modifier.fillMaxWidth()) {
            Text(if (st.conn == ConnState.On) tr("Prekini vezu") else tr("Odustani"))
        }
    }
    HorizontalDivider()
    OutlinedButton(onClick = { c.exportDiary()?.let { share(context, it) } }, Modifier.fillMaxWidth()) { Text(tr("Pošalji dnevnik")) }
    Muted(tr("Dnevnik beleži povezivanje, komande i greške, i kad veza ne uspe. Ostaje na telefonu dok ga ne pošalješ."))

    Languages(c, st)

    if (confirmRelearn && st.conn == ConnState.On) Confirm(
        tr("Očitati vozilo ponovo?"),
        tr("Veza se prekida i ponovo uspostavlja, a zapamćeni podaci o vozilu zamenjuju novim. Logovi i podešavanja ostaju."),
        tr("Očitaj"),
        onDismiss = { confirmRelearn = false }, onConfirm = c::relearn,
    )
    st.mismatch?.let { reason ->
        AlertDialog(
            onDismissRequest = c::dismissMismatch,
            title = { Text(tr("Ovo ne liči na vozilo %s", st.vehicle?.name)) },
            text = {
                Text(
                    tr("%s\n\nAko je ovo drugo vozilo, odustani i izaberi ga ili dodaj novo. ", reason) +
                        tr("Ako je isto vozilo, a promenjen je ECU ili softver, očitaj ga ponovo.")
                )
            },
            confirmButton = { TextButton(onClick = { c.connect(demo = false, relearn = true) }) { Text(tr("Očitaj ponovo")) } },
            dismissButton = { TextButton(onClick = c::dismissMismatch) { Text(tr("Odustani")) } },
        )
    }
    var memory by rememberSaveable { mutableStateOf(false) }
    val readBefore = st.vehicle?.fullReadAt.orEmpty().takeIf { it.isNotEmpty() && !st.demo }
    if (confirmScan && st.conn == ConnState.On) AlertDialog(
        onDismissRequest = { confirmScan = false },
        title = { Text(if (readBefore == null) tr("Pročitati sve iz ECU-a?") else tr("Već pročitano, ponoviti?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (readBefore != null) Text(
                    tr("Ovo vozilo je već pročitano %s, fajl %s. ", readBefore, st.vehicle?.fullReadFile) +
                        tr("Ponovo obično ima smisla samo u drugom stanju motora ili posle nove greške.")
                )
                Text(
                tr("Auto mora da stoji, parkiran. Traje oko 5 minuta i samo se prekida ako auto krene. ") +
                    tr("Najkorisnije je na leru, a još jednom sa ugašenim motorom i uključenim kontaktom.\n\n") +
                    tr("Šalju se samo zahtevi za čitanje i ništa se ne menja u autu. Fiat blokovi su već čitani na jednom Stilu, ") +
                    tr("a identifikacija i lista grešaka ECU-a su nove. Ako primetiš nešto neobično, prekini vezu i ugasi kontakt.\n\n") +
                        tr("Fajl sadrži broj šasije (VIN), pa ga ne objavljuj javno.")
                )
                Toggle(tr("Probaj i memoriju ECU-a, bez otključavanja (samo sa ugašenim motorom)"), memory) { memory = it }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                confirmScan = false
                c.readEverything(memory)
            }) { Text(if (readBefore == null) tr("Pročitaj") else tr("Pročitaj ponovo")) }
        },
        dismissButton = { TextButton(onClick = { confirmScan = false }) { Text(tr("Odustani")) } },
    )
    if (confirm) Confirm(
        tr("Snimanje je u toku"), tr("Prekid veze završava snimanje. Do sada snimljeno ostaje u Logovima."), tr("Prekini"),
        onDismiss = { confirm = false }, onConfirm = c::disconnect,
    )
}

private fun internetText(st: AppState) = when (st.internet) {
    Internet.Mobile -> tr("radi preko mobilnih podataka")
    Internet.Wifi -> tr("radi preko WiFi-ja")
    Internet.None -> tr("ne radi")
}

@Composable
private fun NoInternet(c: Controller, st: AppState) = Card(Modifier.fillMaxWidth()) {
    val context = LocalContext.current
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("Adapter radi, ali telefon trenutno nema internet."), fontWeight = FontWeight.SemiBold)
        if (Build.VERSION.SDK_INT >= 29 && !st.viaApp) {
            Muted(tr("Aplikacija može da se poveže na WiFi adaptera tako da mobilni podaci nastave da rade."))
            OutlinedButton(onClick = c::switchToBoth, enabled = !st.monitoring && st.busy == null) { Text(tr("Poveži da rade oba")) }
        } else Muted(tr("Proveri da su mobilni podaci uključeni i da ima signala."))
        if (Build.VERSION.SDK_INT >= 29) TextButton(
            onClick = { openSettings(context, Settings.Panel.ACTION_INTERNET_CONNECTIVITY) },
        ) { Text(tr("Otvori podešavanja interneta")) }
    }
}

@Composable
private fun Step(number: Int, text: String) = Row(
    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = CircleShape) {
        Box(Modifier.defaultMinSize(32.dp, 32.dp), contentAlignment = Alignment.Center) {
            Text("$number", style = MaterialTheme.typography.titleSmall)
        }
    }
    Text(text, Modifier.weight(1f))
}

/** What is typed under Advanced; kept through rotation and stored on Connect. */
private class AdvancedForm(
    val open: MutableState<Boolean>, val manual: MutableState<Boolean>, val host: MutableState<String>, val port: MutableState<String>,
    val ssid: MutableState<String>, val password: MutableState<String>, val viaApp: MutableState<Boolean>,
    val fiat: MutableState<Boolean>,
) {
    val portNumber get() = port.value.toIntOrNull()?.takeIf { it in 1..65535 }
    val passwordOk get() = password.value.isEmpty() || (password.value.length in 8..63 && password.value.all { it in ' '..'~' })
    val valid get() = (!manual.value || (host.value.isNotEmpty() && portNumber != null)) && passwordOk

    fun save(c: Controller) {
        c.manual = manual.value
        if (manual.value) {
            c.host = host.value
            c.port = portNumber!!
        }
        c.ssid = ssid.value
        c.password = if (ssid.value.isEmpty()) "" else password.value
        c.alwaysViaApp = viaApp.value
        c.fiatBlocks = fiat.value
    }
}

@Composable
private fun rememberAdvancedForm(c: Controller) = AdvancedForm(
    rememberSaveable { mutableStateOf(c.manual) },
    rememberSaveable { mutableStateOf(c.manual) },
    rememberSaveable { mutableStateOf(c.host) },
    rememberSaveable { mutableStateOf(c.port.toString()) },
    rememberSaveable { mutableStateOf(c.ssid) },
    rememberSaveable { mutableStateOf(c.password) },
    rememberSaveable(c.alwaysViaApp) { mutableStateOf(c.alwaysViaApp) },
    rememberSaveable { mutableStateOf(c.fiatBlocks) },
)

@Composable
private fun Advanced(f: AdvancedForm) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { f.open.value = !f.open.value },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr("Napredno"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Icon(
            if (f.open.value) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            if (f.open.value) tr("Sakrij") else tr("Prikaži"),
        )
    }
    if (!f.open.value) return
    Toggle(tr("Ručna adresa adaptera"), f.manual)
    if (f.manual.value) {
        OutlinedTextField(
            f.host.value, { f.host.value = it.trim() }, label = { Text(tr("IP adresa")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            f.port.value, { f.port.value = it.trim() }, label = { Text(tr("Port")) }, singleLine = true, isError = f.portNumber == null,
            supportingText = if (f.portNumber == null) ({ Text(tr("Broj od 1 do 65535")) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
    }
    if (Build.VERSION.SDK_INT >= 29) {
        OutlinedTextField(
            f.ssid.value, { f.ssid.value = it }, label = { Text(tr("Ime WiFi mreže adaptera")) }, singleLine = true,
            supportingText = { Text(tr("Prazno: traže se mreže sa „OBD“ u imenu")) }, modifier = Modifier.fillMaxWidth(),
        )
        if (f.ssid.value.isNotEmpty()) OutlinedTextField(
            f.password.value, { f.password.value = it }, label = { Text(tr("Lozinka, ako je ima")) }, singleLine = true, isError = !f.passwordOk,
            supportingText = if (!f.passwordOk) ({ Text(tr("8 do 63 znaka, bez naših slova")) }) else null,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
        )
        Toggle(tr("Uvek poveži kroz aplikaciju (WiFi i mobilni zajedno)"), f.viaApp)
    }
    Toggle(tr("Fiat podaci u praćenju (zadati pritisak, solenoid)"), f.fiat)
}

@Composable
private fun Toggle(text: String, value: MutableState<Boolean>) = Toggle(text, value.value) { value.value = it }

@Composable
private fun Toggle(text: String, value: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value, role = Role.Switch, onValueChange = onChange),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Text(text, Modifier.weight(1f))
    Switch(value, null)
}

/** Which vehicle this is about; changing it is possible while not connected. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VehicleCard(c: Controller, st: AppState) = Card(Modifier.fillMaxWidth()) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    var naming by rememberSaveable { mutableStateOf("") } // "", "add" or "rename"
    var deleting by rememberSaveable { mutableStateOf(false) }
    val off = st.conn == ConnState.Off
    val v = st.vehicle ?: return@Card
    Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp)) {
        Text(tr("Vozilo"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(v.name, style = MaterialTheme.typography.titleLarge)
        Muted(
            if (v.known == null) tr("Još nije očitano. Očitaće se pri prvom povezivanju.")
            else tr("Očitano %s", v.learnedAt) + if (v.fullReadAt.isNotEmpty()) tr(", ceo ECU %s", v.fullReadAt) else ""
        )
        if (v.vin.isNotEmpty()) Muted("VIN ${v.vin}")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (off && st.vehicles.size > 1) TextButton(onClick = { choosing = true }) { Text(tr("Promeni")) }
            if (off) TextButton(onClick = { naming = "add" }) { Text(tr("Dodaj vozilo")) }
            TextButton(onClick = { naming = "rename" }) { Text(tr("Preimenuj")) }
            if (off && st.vehicles.size > 1) TextButton(onClick = { deleting = true }) { Text(tr("Obriši vozilo"), color = MaterialTheme.colorScheme.error) }
        }
    }
    if (choosing && off) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(tr("Izaberi vozilo")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                st.vehicles.forEach { x ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(x.id == v.id, role = Role.RadioButton) {
                            choosing = false
                            c.selectVehicle(x.id)
                        },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(x.id == v.id, null)
                        Text(x.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choosing = false }) { Text(tr("Odustani")) } },
    )
    if (naming.isNotEmpty()) {
        var name by rememberSaveable(naming) { mutableStateOf(if (naming == "rename") v.name else "") }
        AlertDialog(
            onDismissRequest = { naming = "" },
            title = { Text(if (naming == "rename") tr("Preimenuj vozilo") else tr("Dodaj vozilo")) },
            text = { OutlinedTextField(name, { name = it.take(40) }, label = { Text(tr("Ime, na primer Stilo 1.9 JTD")) }, singleLine = true) },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (naming == "rename") c.renameVehicle(name) else c.addVehicle(name)
                        naming = ""
                    },
                    enabled = name.isNotBlank(),
                ) { Text(tr("Sačuvaj")) }
            },
            dismissButton = { TextButton(onClick = { naming = "" }) { Text(tr("Odustani")) } },
        )
    }
    if (deleting && off) Confirm(
        tr("Obrisati vozilo %s?", v.name), tr("Briše se ono što je o vozilu zapamćeno. Njegovi logovi ostaju na telefonu."), tr("Obriši"),
        onDismiss = { deleting = false }, onConfirm = c::deleteVehicle,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Languages(c: Controller, st: AppState) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically,
) {
    Muted(tr("Jezik"))
    // Language names are always in their own language.
    for ((code, name) in listOf("sr" to "Srpski", "en" to "English")) FilterChip(
        selected = Lang.code == code, onClick = { c.setLanguage(code) }, label = { Text(name) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PressureChoice(c: Controller, st: AppState) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically,
) {
    Muted(tr("Pritisak"))
    for (u in PressureUnit.entries) FilterChip(selected = st.pressure == u, onClick = { c.setPressure(u) }, label = { Text(u.label) })
}

private fun openSettings(context: Context, action: String) {
    runCatching { context.startActivity(Intent(action)) }
}

@Composable
private fun CodesScreen(c: Controller, st: AppState) = Page {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val ready = st.conn == ConnState.On && st.busy == null
    Title(tr("Greške"))
    Button(onClick = c::readCodes, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text(tr("Pročitaj greške")) }
    if (st.conn != ConnState.On) Muted(tr("Prvo se poveži na kartici Veza."))

    st.codes?.let { codes ->
        Muted(tr("Pročitano u %s", codes.readAt.format(DateTimeFormatter.ofPattern("HH:mm:ss"))))
        CodeList(tr("Sačuvane"), codes.stored)
        CodeList(tr("Na čekanju (pending)"), codes.pending)
    }
    st.freeze?.let { ff ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("Freeze frame: %s", ff.code ?: ff.note), fontWeight = FontWeight.SemiBold)
                if (ff.values.isNotEmpty()) Muted(tr("Stanje koje je ECU sačuvao uz grešku:"))
                ff.values.forEach { Field(it.first, it.second) }
            }
        }
    }
    if (st.codes != null) {
        OutlinedButton(
            onClick = { confirm = true },
            enabled = ready,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(tr("Obriši greške")) }
    }
    // The dialog survives rotation, so it must not outlive the connection it was opened for.
    if (confirm && ready) Confirm(
        tr("Obrisati greške iz ECU-a?"),
        tr("Brišu se sve greške motora i freeze frame, i to se ne može vratiti. ") +
            tr("Pre brisanja aplikacija sama sačuva izveštaj; ako to ne uspe, ne briše ništa.\n\n") +
            tr("Najsigurnije je sa ugašenim motorom i uključenim kontaktom. Ako motor radi, pitaću još jednom."),
        tr("Obriši"),
        onDismiss = { confirm = false }, onConfirm = { c.clearCodes() },
    )
    LaunchedEffect(ready) { if (!ready) confirm = false }
    val situation = st.clearSituation
    if (situation != null && ready) Confirm(
        situation,
        tr("Ipak obrisati greške? ECU može da odbije, a motor može kratko promeniti rad dok se regulacija turbine resetuje. ") +
            tr("Ako voziš, neka ovo potvrdi saputnik ili prvo stani."),
        tr("Ipak obriši"),
        onDismiss = c::cancelClear, onConfirm = { c.clearCodes(confirmed = true) },
    )
}

@Composable
private fun CodeList(title: String, codes: List<String>?) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold)
        when {
            codes == null -> Text(tr("ECU nije odgovorio. To ne znači da nema grešaka."))
            codes.isEmpty() -> Text(tr("Nema"))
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
    val chosen = st.followed
    // A commanded value is drawn on the chart of its actual value, not on its own.
    val paired = chosen.mapNotNull { it.pairKey }.filter { k -> chosen.any { it.key == k } }.toSet()
    val shownCharts = chosen.filter { it.key !in paired }
    val shownCursor = cursor?.takeIf { it >= chart.now - Controller.WINDOW_MS }

    if (st.conn == ConnState.Off) {
        Page {
            Title(tr("Praćenje"))
            Muted(tr("Prvo se poveži na kartici Veza."))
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
                Muted(tr("„Prati“ samo prikazuje vrednosti. „Snimaj“ ih i čuva u log, proverava greške na 10 s i radi sa ugašenim ekranom."))
            }
            if (chart.series.isNotEmpty()) items(shownCharts, key = { it.key }) { s ->
                val commanded = s.pairKey?.takeIf { it in paired }?.let { chart.series[it] ?: emptyList() }
                SensorChart(s, chart.series[s.key] ?: emptyList(), commanded, chart.marks, chart.now, shownCursor, frozen != null, st.pressure) { cursor = it }
            }
        }
    }
    if (picking) AlertDialog(
        onDismissRequest = { picking = false },
        title = { Text(tr("Parametri")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Muted(tr("Najvažniji se čitaju u svakom krugu, ostali naizmenično, pa slobodno prati sve."))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = c::followAll, label = { Text(tr("Sve")) })
                    AssistChip(onClick = c::followTurbo, label = { Text(tr("Samo turbo")) })
                }
                PressureChoice(c, st)
                st.sensors.forEach { s ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(s.key !in st.hidden, role = Role.Checkbox) { c.choose(s.key, it) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(s.key !in st.hidden, null)
                        Text(if (s.unit.isEmpty()) s.name else "${s.name} (${st.pressure.units(s.unit)})")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { picking = false }) { Text(tr("Gotovo")) } },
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
        if (st.conn == ConnState.Connecting && st.canRetryNetwork) OutlinedButton(onClick = c::retryNetwork) { Text(tr("Traži WiFi adaptera")) }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (st.recording != null) {
                // One stop button only: while recording, nothing next to it can end the recording by mistake.
                Button(onClick = c::stopRecording) { Text(tr("Završi snimanje")) }
            } else {
                Button(
                    onClick = {
                        onRestart()
                        if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else c.startRecording()
                    },
                    enabled = canStart,
                ) { Text(tr("Snimaj")) }
                if (st.monitoring) OutlinedButton(onClick = c::stopMonitoring) { Text(tr("Zaustavi praćenje")) }
                else OutlinedButton(
                    onClick = {
                        onRestart()
                        c.startMonitoring()
                    },
                    enabled = canStart,
                ) { Text(tr("Samo prati")) }
            }
            AssistChip(onClick = onPick, label = { Text(tr("Parametri (%s)", chosen)) })
            if (st.monitoring) {
                FilterChip(
                    selected = paused,
                    onClick = {
                        onRestart()
                        c.togglePause()
                    },
                    label = { Text(tr("Pauza prikaza")) },
                )
                AssistChip(onClick = c::mark, label = { Text(tr("Označi")) })
            }
        }
        if (st.monitoring) Muted(tr("%.1f očitavanja/s").format(st.rate) + (if (chart.now > 0) " · ${Controller.clockOf(chart.now)}" else "") + if (paused) tr(" · prikaz pauziran") else "")
        val kinds = chart.marks.map { it.kind }.toSet()
        if (kinds.isNotEmpty()) MarkLegend(kinds)
        Spacer(Modifier.height(4.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogsScreen(c: Controller, st: AppState) {
    val context = LocalContext.current
    var all by rememberSaveable { mutableStateOf(false) }
    val files = st.files.filter { all || c.vehicleOf(it) == st.vehicle?.id || c.vehicleOf(it) == null }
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
        item(span = { GridItemSpan(maxLineSpan) }) { Title(tr("Logovi")) }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Muted(
                if (files.isEmpty()) tr("Još nema snimaka. Snimi vožnju na kartici Praćenje ili napravi izveštaj na kartici Veza.")
                else tr("Za slanje treba internet: mobilni podaci mogu da rade i dok si povezan na adapter.")
            )
        }
        if (st.vehicles.size > 1) item(span = { GridItemSpan(maxLineSpan) }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !all, onClick = { all = false }, label = { Text(st.vehicle?.name.orEmpty()) })
                FilterChip(selected = all, onClick = { all = true }, label = { Text(tr("Sva vozila")) })
            }
        }
        items(files, key = { it.path }) { f ->
            val active = f == st.recording
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
                    Text(f.name, fontWeight = FontWeight.SemiBold)
                    Muted(
                        if (active) tr("Snimanje u toku")
                        else fileTime(f) + " · ${(f.length() + 1023) / 1024} KB"
                    )
                    if (!active) FlowRow(itemVerticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { share(context, f) }) {
                            Icon(Icons.Default.Share, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr("Podeli"))
                        }
                        TextButton(onClick = {
                            toSave = f.name
                            save.launch(f.name)
                        }) { Text(tr("Sačuvaj na telefon")) }
                        IconButton(onClick = { toDelete = f.name }) { Icon(Icons.Default.Delete, tr("Obriši fajl %s", f.name)) }
                    }
                }
            }
        }
    }
    st.files.firstOrNull { it.name == toDelete }?.let { f ->
        Confirm(
            tr("Obrisati fajl?"), tr("%s se trajno briše sa telefona.", f.name), tr("Obriši"),
            onDismiss = { toDelete = null }, onConfirm = { c.delete(f) },
        )
    }
}

/** When it was made; for a recording, from when to when. */
private fun fileTime(f: File): String {
    val day = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.ROOT)
    val end = Date(f.lastModified())
    val started = Regex("""-(\d{8}-\d{6})\.csv$""").find(f.name)?.groupValues?.get(1) ?: return day.format(end)
    val start = runCatching { SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).parse(started) }.getOrNull() ?: return day.format(end)
    val s = ((end.time - start.time) / 1000).coerceAtLeast(0)
    val sameDay = day.format(start).take(10) == day.format(end).take(10)
    return day.format(start) + " – " + (if (sameDay) day.format(end).drop(11) else day.format(end)) + " (%d:%02d:%02d)".format(s / 3600, s / 60 % 60, s % 60)
}

/** The save screen has already created an empty document; it must not be left behind looking like a real one. */
private fun copyOut(context: Context, f: File?, target: Uri): String {
    val r = runCatching {
        requireNotNull(f) { tr("fajl više ne postoji") }
        val copied = context.contentResolver.openOutputStream(target)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        check(copied == f.length()) { tr("kopirano %s od %s bajtova", copied, f.length()) }
    }
    if (r.isSuccess) return tr("Sačuvano na telefon")
    runCatching { DocumentsContract.deleteDocument(context.contentResolver, target) }
    return tr("Čuvanje nije uspelo: %s", r.exceptionOrNull()?.message)
}

private fun share(context: Context, f: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
    val send = Intent(Intent.ACTION_SEND)
        .setType(if (f.extension == "csv") "text/csv" else "text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, f.name))
}
