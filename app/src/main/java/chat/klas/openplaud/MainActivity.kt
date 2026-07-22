package chat.klas.openplaud

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import chat.klas.openplaud.pen.SyncManager
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val ctx = LocalContext.current
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> darkColorScheme(); else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                Surface(color = MaterialTheme.colorScheme.background) { App(this) }
            }
        }
    }
}

fun appVersion(ctx: Context): String = try {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
} catch (e: Exception) { "?" }

private fun prefs(ctx: Context) = ctx.getSharedPreferences("openplaud", Context.MODE_PRIVATE)

/** Ask Android to exempt the app from battery optimization so the foreground call-
 *  recording service isn't killed in the background. No-op if already exempt. */
private fun askBatteryExemption(ctx: Context) {
    runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
            ctx.startActivity(android.content.Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:${ctx.packageName}")
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

@Composable
fun App(ctx: Context) {
    val p = prefs(ctx)
    var url by remember { mutableStateOf(p.getString("url", "") ?: "") }
    var token by remember { mutableStateOf(p.getString("token", "") ?: "") }
    var configured by remember { mutableStateOf(token.isNotBlank()) }
    var selected by remember { mutableStateOf<Recording?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    val api = remember(url, token) { Api(url, token) }

    when {
        !configured -> SettingsScreen(ctx, url, token, firstRun = true, onSave = { u, t ->
            p.edit().putString("url", u).putString("token", t).apply(); url = u; token = t; configured = true
        }, onBack = {})
        showSettings -> SettingsScreen(ctx, url, token, firstRun = false, onSave = { u, t ->
            p.edit().putString("url", u).putString("token", t).apply(); url = u; token = t; showSettings = false
        }, onBack = { showSettings = false })
        selected != null -> DetailScreen(api, selected!!) { selected = null }
        else -> ListScreen(api, onOpen = { selected = it }, onSettings = { showSettings = true })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(ctx: Context, url0: String, token0: String, firstRun: Boolean,
                   onSave: (String, String) -> Unit, onBack: () -> Unit) {
    var url by remember { mutableStateOf(url0) }
    var token by remember { mutableStateOf(token0) }
    var autoRecord by remember { mutableStateOf(CallRecordService.running) }
    val scope = rememberCoroutineScope()

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) { CallRecordService.start(ctx); autoRecord = true; askBatteryExemption(ctx) }
        else android.widget.Toast.makeText(ctx, "Chybí oprávnění (telefon/Bluetooth/oznámení)", android.widget.Toast.LENGTH_LONG).show()
    }
    fun toggleAuto(on: Boolean) {
        if (!on) { CallRecordService.stop(ctx); autoRecord = false; return }
        val need = buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { add(Manifest.permission.BLUETOOTH_CONNECT); add(Manifest.permission.BLUETOOTH_SCAN) }
        }
        val missing = need.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { CallRecordService.start(ctx); autoRecord = true; askBatteryExemption(ctx) } else permLauncher.launch(missing.toTypedArray())
    }

    Scaffold(topBar = {
        CenterAlignedTopAppBar(title = { Text(if (firstRun) "Vokta" else "Nastavení") },
            navigationIcon = { if (!firstRun) IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "zpět") } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {

            if (!firstRun) {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Automatické nahrávání hovorů", style = MaterialTheme.typography.titleMedium)
                            Text(if (autoRecord) "Aktivní — zařízení musí být zapnuté a poblíž"
                                 else "Nahraje každý hovor (odchozí i příchozí)",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = autoRecord, onCheckedChange = { toggleAuto(it) })
                    }
                }
            }

            Text("Připojení k serveru", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(url, { url = it }, label = { Text("Server URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it }, label = { Text("Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { onSave(url.trim(), token.trim()) }, enabled = token.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(if (firstRun) "Uložit a pokračovat" else "Uložit") }

            if (!firstRun) OutlinedButton(onClick = {
                scope.launch {
                    val a = Api(url.trim(), token.trim())
                    val v = Ota.check(ctx, a)
                    when {
                        v == null -> android.widget.Toast.makeText(ctx, "Máš nejnovější verzi.", android.widget.Toast.LENGTH_SHORT).show()
                        Ota.startBackgroundDownload(ctx, a, token.trim()) ->
                            android.widget.Toast.makeText(ctx, "Stahuji ${v.name} na pozadí — instalace se spustí sama.", android.widget.Toast.LENGTH_LONG).show()
                        else -> android.widget.Toast.makeText(ctx, "Povol instalaci aplikací a zkus znovu.", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.SystemUpdate, null); Spacer(Modifier.width(8.dp)); Text("Zkontrolovat aktualizace")
            }

            Spacer(Modifier.weight(1f))
            Text("Vokta • verze ${appVersion(ctx)}", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListScreen(api: Api, onOpen: (Recording) -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<Recording>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var update by remember { mutableStateOf<Api.Version?>(null) }
    var updating by remember { mutableStateOf(false) }
    var showSync by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    fun reload() {
        loading = true; error = null
        scope.launch {
            try { items = api.listRecordings(query) } catch (e: Exception) { error = e.message }
            loading = false
        }
    }
    // Auto-check for updates on open and periodically, so a new version surfaces
    // without reopening the app. The Refresh button also forces an immediate check.
    LaunchedEffect(Unit) {
        while (true) {
            if (update == null && !updating) update = Ota.check(ctx, api)
            kotlinx.coroutines.delay(60_000)
        }
    }
    // Load on mount and re-search (debounced) as the query changes.
    LaunchedEffect(query) { if (query.isNotEmpty()) kotlinx.coroutines.delay(350); reload() }
    // After a background sync finishes, wait for server-side transcription then
    // refresh the list so newly-synced calls appear without a manual refresh.
    var lastSyncSeen by remember { mutableStateOf(CallRecordService.lastSyncEpoch) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(3000)
            val ls = CallRecordService.lastSyncEpoch
            if (ls != lastSyncSeen) { lastSyncSeen = ls; kotlinx.coroutines.delay(9000); reload() }
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Vokta") },
                actions = {
                    IconButton(onClick = { reload(); scope.launch { update = Ota.check(ctx, api) } }) {
                        Icon(Icons.Filled.Refresh, "obnovit")
                    }
                    IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "nastavení") }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (CallRecordService.running) {
                        CallRecordService.syncNow(ctx)
                        android.widget.Toast.makeText(ctx, "Synchronizuji na pozadí…", android.widget.Toast.LENGTH_SHORT).show()
                        scope.launch { kotlinx.coroutines.delay(6000); reload() }
                    } else showSync = true
                },
                icon = { Icon(Icons.Filled.Sync, null) }, text = { Text("Synchronizovat") }
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            update?.let { v ->
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        val tint = MaterialTheme.colorScheme.onTertiaryContainer
                        Icon(Icons.Filled.SystemUpdate, null, tint = tint); Spacer(Modifier.width(10.dp))
                        if (updating) {
                            Text("Stahuji ${v.name} na pozadí — instalace se spustí sama. Můžeš přepnout aplikaci.",
                                Modifier.weight(1f), color = tint, style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("Nová verze ${v.name}", Modifier.weight(1f), color = tint)
                            TextButton(onClick = {
                                val ok = Ota.startBackgroundDownload(ctx, api, api.bearer)
                                if (ok) {
                                    updating = true
                                    android.widget.Toast.makeText(ctx, "Stahuji na pozadí — po dokončení se spustí instalace.", android.widget.Toast.LENGTH_LONG).show()
                                } else android.widget.Toast.makeText(ctx, "Povol instalaci aplikací a klepni znovu.", android.widget.Toast.LENGTH_LONG).show()
                            }) { Text("Aktualizovat") }
                        }
                    }
                }
            }
            DeviceDashboard(ctx, onSettings)
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text("Hledat v přepisech") },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, "vymazat") } },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            )
            Box(Modifier.fillMaxSize()) {
                when {
                    loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    error != null -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Chyba: $error", color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(8.dp)); FilledTonalButton(onClick = { reload() }) { Text("Zkusit znovu") }
                    }
                    items.isEmpty() -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Outlined.GraphicEq, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        Text(if (query.isBlank()) "Zatím žádné nahrávky" else "Nic nenalezeno",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                        items(items) { r -> RecordingRow(r) { onOpen(r) } }
                    }
                }
            }
        }
    }
    if (showSync) SyncSheet(ctx, api, onDone = { showSync = false; reload() })
}

/** Live device dashboard: connection, battery, last sync, and a manual meeting-record button. */
@Composable
fun DeviceDashboard(ctx: Context, onSettings: () -> Unit) {
    var running by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    var battery by remember { mutableStateOf(-1) }
    var syncing by remember { mutableStateOf(false) }
    var manualRec by remember { mutableStateOf(false) }
    var manualStart by remember { mutableStateOf(0L) }
    var lastSync by remember { mutableStateOf(0L) }
    var deviceMode by remember { mutableStateOf(-1) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            running = CallRecordService.running; connected = CallRecordService.connected
            battery = CallRecordService.battery; syncing = CallRecordService.syncing
            manualRec = CallRecordService.manualRecording; manualStart = CallRecordService.manualStartEpoch
            lastSync = CallRecordService.lastSyncEpoch; now = System.currentTimeMillis()
            deviceMode = CallRecordService.deviceMode
            kotlinx.coroutines.delay(1000)
        }
    }

    ElevatedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Nahrávání není aktivní", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onSettings) { Text("Zapnout") }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val dot = when { manualRec -> Color(0xFFE53935); connected -> Color(0xFF43A047); else -> MaterialTheme.colorScheme.outline }
                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(50)).background(dot))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when { manualRec -> "Nahrávám"; syncing -> "Synchronizuji"; connected -> "Připojeno"; else -> "Odpojeno" },
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium
                    )
                    if (battery in 0..100) Text("🔋 $battery %", style = MaterialTheme.typography.titleMedium)
                }
                val info = when {
                    manualRec -> "Schůzka · ${fmtElapsed(now - manualStart)}"
                    lastSync > 0 -> "Synchronizováno ${fmtAgo(now - lastSync)}"
                    connected -> "Zařízení je připraveno"
                    else -> "Zapni diktafon a měj ho poblíž"
                }
                Text(info, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

                val mode = modeOf(deviceMode)
                // While the dashboard is visible, poll the switch position frequently so
                // flipping the physical switch is reflected within ~1 second.
                LaunchedEffect(Unit) {
                    while (true) {
                        if (CallRecordService.running && CallRecordService.connected &&
                            !CallRecordService.manualRecording && !CallRecordService.syncing)
                            CallRecordService.refreshStatus(ctx)
                        kotlinx.coroutines.delay(2000)
                    }
                }
                // Only show the mode line once it's actually known (no "zjišťuji" noise).
                if (connected && !manualRec && mode != null) {
                    val icon = if (mode == MODE_CALL) "📞" else "👥"
                    Text("Režim přepínače: $icon $mode", style = MaterialTheme.typography.bodyMedium)
                }

                // Calls are captured automatically, so the manual button is for meetings
                // only. In call mode we just reassure the user that recording is automatic.
                when {
                    manualRec -> Button(
                        onClick = { CallRecordService.toggleRecord(ctx) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth()
                    ) { Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(8.dp)); Text("Zastavit nahrávání") }

                    mode == MODE_MEETING -> Button(
                        onClick = { CallRecordService.toggleRecord(ctx) },
                        enabled = connected, modifier = Modifier.fillMaxWidth()
                    ) { Icon(Icons.Filled.FiberManualRecord, null); Spacer(Modifier.width(8.dp)); Text("Nahrát schůzku") }

                    mode == MODE_CALL -> Text("📞 Hovory se nahrávají automaticky.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

const val MODE_MEETING = "Schůzka"
const val MODE_CALL = "Hovor"

/** Plaud-style note templates (id → Czech label) shaping the AI note's emphasis. */
val NOTE_TEMPLATES = listOf("call" to "Hovor", "meeting" to "Schůzka", "interview" to "Rozhovor", "personal" to "Osobní")

/** Maps the device's 0x0f switch byte (payload[3]) to the physical slide-switch
 *  position. Verified against live behaviour: 0x01 = meeting, 0x02 = call.
 *  null = not yet read. */
private fun modeOf(mode: Int): String? = when (mode) {
    1 -> MODE_MEETING
    2 -> MODE_CALL
    else -> null
}

private fun fmtElapsed(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60)
}
private fun fmtAgo(ms: Long): String {
    val m = ms / 60000
    return when { m < 1 -> "právě teď"; m < 60 -> "před $m min"; else -> "před ${m / 60} h" }
}

@Composable
fun RecordingRow(r: Recording, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(prettyTs(r), fontWeight = FontWeight.SemiBold) },
        supportingContent = {
            Column {
                Text(buildString {
                    append("${fmtDur(r.duration)} · ${r.numSpeakers} mluvčí")
                    if (r.summary != null) append(" · poznámka ✓")
                }, style = MaterialTheme.typography.bodySmall)
                Text(r.transcript.take(60), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        leadingContent = { Icon(Icons.Outlined.GraphicEq, null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = {
            // All listed recordings live in the cloud; the trailing mark only flags "kept/reviewed".
            if (r.reviewed) Icon(Icons.Filled.CheckCircle, "ponecháno", tint = MaterialTheme.colorScheme.primary)
        },
        modifier = Modifier.clickable(onClick = onClick)
    )
    HorizontalDivider()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncSheet(ctx: Context, api: Api, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val logLines = remember { mutableStateListOf<String>() }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var started by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) startSync(scope, ctx, api, logLines, { progress = it }, { running = it })
        else logLines.add("Chybí oprávnění Bluetooth.")
    }
    fun begin() {
        started = true; running = true; logLines.clear()
        val need = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN) else arrayOf()
        val missing = need.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
        else startSync(scope, ctx, api, logLines, { progress = it }, { running = it })
    }

    ModalBottomSheet(onDismissRequest = onDone) {
        Column(Modifier.padding(24.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Synchronizace přes Bluetooth", style = MaterialTheme.typography.titleLarge)
            Text("Stáhne nahrávky ze zařízení do aplikace a smaže je ze zařízení.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (running) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            if (logLines.isNotEmpty()) Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
                    logLines.takeLast(30).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            if (!started) Button(onClick = { begin() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.Filled.Sync, null); Spacer(Modifier.width(8.dp)); Text("Spustit synchronizaci")
            } else if (!running) FilledTonalButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Hotovo") }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun startSync(scope: kotlinx.coroutines.CoroutineScope, ctx: Context, api: Api,
    logLines: androidx.compose.runtime.snapshots.SnapshotStateList<String>,
    setProgress: (Float) -> Unit, setRunning: (Boolean) -> Unit) {
    scope.launch {
        val res = SyncManager(ctx, api) { logLines.add(it) }.run(deleteAfter = true) { _, got, total ->
            setProgress(if (total > 0) got.toFloat() / total else 0f)
        }
        logLines.add("Hotovo: ${res.synced} synchronizováno, ${res.failed} chyb.")
        setRunning(false)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(api: Api, rec0: Recording, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rec by remember { mutableStateOf(rec0) }
    var busy by remember { mutableStateOf(false) }
    var template by remember { mutableStateOf(rec0.note?.template ?: rec0.template ?: "call") }
    var toast by remember { mutableStateOf<String?>(null) }
    val player = remember { MediaPlayer() }
    var playing by remember { mutableStateOf(false) }
    var prepared by remember { mutableStateOf(false) }
    var preparing by remember { mutableStateOf(false) }
    var posMs by remember { mutableStateOf(0) }
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf<String?>(null) }
    var asking by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { runCatching { player.release() } } }

    // Lazily fetch the full recording (with per-line segment timings) for tap-to-seek.
    LaunchedEffect(rec0.id) {
        runCatching { api.get(rec0.id) }.onSuccess { if (it.segments != null) rec = it }
    }
    // Follow playback position so the active line stays highlighted.
    LaunchedEffect(playing) {
        while (playing) {
            posMs = runCatching { player.currentPosition }.getOrDefault(posMs)
            kotlinx.coroutines.delay(200)
        }
    }

    fun preparedThen(action: () -> Unit) {
        if (prepared) { action(); return }
        preparing = true
        runCatching {
            player.reset(); player.setDataSource(rec.audioUrl(api))
            player.setOnPreparedListener { prepared = true; preparing = false; action() }
            player.setOnErrorListener { _, _, _ -> preparing = false; playing = false; toast = "přehrávání selhalo"; true }
            player.setOnCompletionListener { playing = false }
            player.prepareAsync()
        }.onFailure { preparing = false; toast = "přehrávání selhalo" }
    }
    fun togglePlay() {
        if (playing) { player.pause(); playing = false }
        else preparedThen { player.start(); playing = true }
    }
    fun seekTo(ms: Int) = preparedThen { player.seekTo(ms); player.start(); playing = true; posMs = ms }

    Scaffold(topBar = {
        TopAppBar(title = { Text(prettyTs(rec)) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "zpět") } },
            actions = {
                IconButton(onClick = { shareRecording(ctx, rec) }) { Icon(Icons.Filled.Share, "sdílet") }
            })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("${fmtDur(rec.duration)} · ${rec.numSpeakers} mluvčí",
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

            OutlinedButton(onClick = { togglePlay() }, enabled = !preparing, modifier = Modifier.fillMaxWidth()) {
                if (preparing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null)
                Spacer(Modifier.width(8.dp)); Text(if (preparing) "Načítám…" else if (playing) "Pauza" else "Přehrát nahrávku")
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Poznámka", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        NOTE_TEMPLATES.forEach { (id, label) ->
                            FilterChip(selected = template == id, onClick = { template = id }, label = { Text(label) })
                        }
                    }
                    val note = rec.note
                    if (note != null && !busy) {
                        if (note.tldr.isNotBlank()) Text(note.tldr, style = MaterialTheme.typography.bodyMedium)
                        if (note.actionItems.isNotEmpty()) {
                            Text("Úkoly", style = MaterialTheme.typography.titleSmall)
                            note.actionItems.forEach { item ->
                                Row {
                                    Text("☐ ", style = MaterialTheme.typography.bodyMedium)
                                    Text(item, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        if (note.topics.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                note.topics.forEach { topic ->
                                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(50)) {
                                        Text(topic, Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer)
                                    }
                                }
                            }
                        }
                    }
                    Button(onClick = {
                        busy = true
                        scope.launch {
                            try { rec = rec.copy(note = api.makeNote(rec.id, template, force = rec.note != null), template = template) }
                            catch (e: Exception) { toast = "poznámka selhala: ${e.message}" }
                            busy = false
                        }
                    }, enabled = !busy) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(if (rec.note == null) "Vytvořit poznámku" else "Přegenerovat")
                    }
                }
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Zeptat se AI", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = question, onValueChange = { question = it },
                        placeholder = { Text("Např. Na čem jsme se domluvili?") },
                        singleLine = false, modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            val q = question.trim(); if (q.isEmpty()) return@Button
                            asking = true; answer = null
                            scope.launch {
                                try { answer = api.ask(rec.id, q) }
                                catch (e: Exception) { toast = "dotaz selhal: ${e.message}" }
                                asking = false
                            }
                        },
                        enabled = !asking && question.isNotBlank()
                    ) {
                        if (asking) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else { Icon(Icons.Filled.QuestionAnswer, null); Spacer(Modifier.width(8.dp)); Text("Zeptat se") }
                    }
                    answer?.let {
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()) {
                            Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            if (rec.inMemory) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(onClick = {
                        scope.launch {
                            try { api.setReviewed(rec.id, !rec.reviewed); rec = rec.copy(reviewed = !rec.reviewed) }
                            catch (e: Exception) { toast = e.message }
                        }
                    }) { Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(if (rec.reviewed) "Zrušit" else "Ponechat") }
                    OutlinedButton(onClick = {
                        scope.launch {
                            try { api.delete(rec.id); rec = rec.copy(inMemory = false); toast = "asistent tuto nahrávku už nezná" }
                            catch (e: Exception) { toast = e.message }
                        }
                    }) { Icon(Icons.Filled.VisibilityOff, null); Spacer(Modifier.width(4.dp)); Text("Skrýt před asistentem") }
                }
                Text("Asistent přestane tuto nahrávku používat ve svých znalostech (shrnutí, briefingy). Zvuk i přepis zůstávají uložené.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("Asistent tuto nahrávku nepoužívá ve svých znalostech. Zvuk i přepis jsou stále uložené.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Přepis", style = MaterialTheme.typography.titleMedium)
                val segs = rec.segments
                if (!segs.isNullOrEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text("(klepnutím přehrát od místa)", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            val segs = rec.segments
            if (!segs.isNullOrEmpty()) {
                val posSec = posMs / 1000.0
                val activeIdx = if (playing) segs.indexOfLast { posSec >= it.start } else -1
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    segs.forEachIndexed { i, s ->
                        val active = i == activeIdx
                        Surface(
                            onClick = { seekTo((s.start * 1000).toInt()) },
                            shape = RoundedCornerShape(6.dp),
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(vertical = 6.dp, horizontal = 8.dp)) {
                                Text(fmtClock(s.start), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(42.dp))
                                Text(
                                    (if (s.speaker != null) "[${s.speaker}] " else "") + s.text.trim(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            } else {
                Text(rec.transcript, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(40.dp))
        }
    }
    toast?.let { LaunchedEffect(it) { android.widget.Toast.makeText(ctx, it, android.widget.Toast.LENGTH_SHORT).show(); toast = null } }
}

private fun fmtClock(sec: Double): String {
    val t = sec.toInt(); return "%d:%02d".format(t / 60, t % 60)
}

/** Export a recording's summary + transcript through the Android share sheet. */
private fun shareRecording(ctx: Context, rec: Recording) {
    val body = buildString {
        append("Vokta — ").append(prettyTs(rec)).append("\n")
        append("${fmtDur(rec.duration)} · ${rec.numSpeakers} mluvčí\n\n")
        val note = rec.note
        if (note != null) {
            if (note.tldr.isNotBlank()) append("SHRNUTÍ\n").append(note.tldr).append("\n\n")
            if (note.actionItems.isNotEmpty()) { append("ÚKOLY\n"); note.actionItems.forEach { append("• ").append(it).append("\n") }; append("\n") }
            if (note.topics.isNotEmpty()) append("TÉMATA\n").append(note.topics.joinToString(", ")).append("\n\n")
        } else rec.summary?.let { append("SHRNUTÍ\n").append(it).append("\n\n") }
        append("PŘEPIS\n")
        val segs = rec.segments
        if (!segs.isNullOrEmpty())
            segs.forEach { s -> append(fmtClock(s.start)).append("  ")
                .append(if (s.speaker != null) "[${s.speaker}] " else "").append(s.text.trim()).append("\n") }
        else append(rec.transcript)
    }
    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_SUBJECT, "Vokta — ${prettyTs(rec)}")
        putExtra(android.content.Intent.EXTRA_TEXT, body)
    }
    runCatching { ctx.startActivity(android.content.Intent.createChooser(send, "Sdílet přepis")) }
}

private fun Recording.audioUrl(api: Api) = "${api.audioBase}/api/mobile/audio/$id?token=${api.bearer}"
private fun fmtDur(s: Int) = if (s >= 60) "${s / 60}:${(s % 60).toString().padStart(2, '0')}" else "${s}s"

/** Display the recording's own local time — from the filename (Call-YYYYMMDDhhmmss,
 *  which is the pen's clock), falling back to the UTC event timestamp converted to
 *  the phone's local timezone. Fixes the previous UTC-shown-as-local offset. */
private fun prettyTs(r: Recording): String {
    Regex("(\\d{4})(\\d{2})(\\d{2})(\\d{2})(\\d{2})\\d{2}").find(r.filename ?: "")?.let { m ->
        val (y, mo, d, h, mi) = m.destructured
        return "${d.trimStart('0')}.${mo.trimStart('0')}. $h:$mi"
    }
    return try {
        val z = java.time.OffsetDateTime.parse(r.timestamp).atZoneSameInstant(java.time.ZoneId.systemDefault())
        "%d.%d. %02d:%02d".format(z.dayOfMonth, z.monthValue, z.hour, z.minute)
    } catch (e: Exception) { r.timestamp.take(16) }
}
