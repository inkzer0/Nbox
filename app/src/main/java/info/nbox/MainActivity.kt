package info.nbox

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        publishNboxShortcuts(this)
        setContent { Nbox() }
    }

    private suspend fun readFile(uri: Uri): String = withContext(Dispatchers.IO) {
        contentResolver.openInputStream(uri)?.use { stream ->
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                require(result.size() + count <= MAX_CONFIG_BYTES)
                result.write(buffer, 0, count)
            }
            decodeSubscriptionText(result.toByteArray()).removePrefix("\uFEFF")
        } ?: error("Cannot open file")
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Nbox() {
        val settingsSnapshot by settingsFlow.collectAsState(initial = null)
        val prefs = settingsSnapshot ?: Settings()
        val scope = rememberCoroutineScope()
        var page by rememberSaveable { mutableIntStateOf(0) }
        var pending by rememberSaveable { mutableStateOf(false) }
        var attemptedAutoOpen by rememberSaveable { mutableStateOf(false) }
        var waitingForPermission by rememberSaveable { mutableStateOf(false) }
        var current by remember { mutableStateOf(RunningState()) }
        val profilesDao = remember { ProfilesDatabase.get(this).profiles() }
        val profileList by remember { profilesDao.profiles() }.collectAsState(initial = null)
        val sources by remember { profilesDao.sources() }.collectAsState(initial = emptyList())
        val subscriptions = remember { SubscriptionRefresh(this, profilesDao) }
        var subscriptionDialog by remember { mutableStateOf(false) }
        var editSubscription by remember { mutableStateOf<Pair<NativeProfile, SubscriptionSource>?>(null) }
        var subscriptionBusy by remember { mutableStateOf(false) }
        var nodeEdit by remember { mutableStateOf<NodeDraft?>(null) }
        var viewedGroup by rememberSaveable { mutableStateOf("") }
        var importTarget by rememberSaveable { mutableStateOf("") }
        var exportTarget by rememberSaveable { mutableStateOf("") }
        var groupSearch by rememberSaveable { mutableStateOf("") }
        var sortMode by rememberSaveable { mutableStateOf("saved") }
        var listNode by rememberSaveable { mutableStateOf("") }
        var chainDraft by remember { mutableStateOf<NativeProfile?>(null) }
        var editGroup by remember { mutableStateOf<NativeProfile?>(null) }
        var removeNode by remember { mutableStateOf<Pair<NativeProfile, String>?>(null) }
        var shareNode by remember { mutableStateOf<String?>(null) }
        val selected = profileList?.firstOrNull { it.id == prefs.profile }
        val selectedTag = prefs.node
        val groups = profileList.orEmpty()
        val view = groups.firstOrNull { it.id == viewedGroup } ?: selected ?: groups.firstOrNull()
        val localGroups = groups.filter { candidate -> !candidate.full && candidate.chainLanding.isEmpty() && sources.none { it.id == candidate.id } }
        val completeConfig = selected?.full == true
        val configLoaded = settingsSnapshot != null && profileList != null
        val selectedTitle = selected?.let { if (it.full) it.name else selectedTag }
        var paste by rememberSaveable { mutableStateOf(false) }
        var pasted by remember { mutableStateOf("") }
        var chooseMode by rememberSaveable { mutableStateOf(false) }
        val messages = remember { SnackbarHostState() }
        fun say(message: String) { scope.launch { messages.showSnackbar(message) } }
        var manageConnections by remember { mutableStateOf(false) }
        var editProbeUrl by remember { mutableStateOf(false) }
        var diagnosisBusy by remember { mutableStateOf(false) }
        var diagnosisResult by remember { mutableStateOf<Pair<String, String>?>(null) }
        var groupDelays by remember { mutableStateOf(emptyMap<String, Map<String, Int?>>()) }
        fun probeGroups(profiles: List<NativeProfile>) {
            if (diagnosisBusy) return
            diagnosisBusy = true
            scope.launch {
                var success = 0
                var total = 0
                try {
                    for (group in profiles) {
                        for (batch in group.tags().chunked(NATIVE_PROBE_BATCH)) {
                            val results = withContext(Dispatchers.IO) {
                                try {
                                    val actual = TunnelService.state(this@MainActivity)
                                    val data = callDiagnostics(this@MainActivity, actual, group,
                                        "diagnostic-latency", batch, prefs.probeUrl, selectedTag)
                                    batch.associateWith { if (data.isNull(it)) null else data.getInt(it) }
                                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (_: Exception) { batch.associateWith { null } }
                            }
                            total += results.size
                            success += results.count { it.value != null }
                            groupDelays = groupDelays + (group.id to (groupDelays[group.id].orEmpty() + results))
                        }
                    }
                    say(term(R.string.nx_3e220eaae585, success, total))
                } finally { diagnosisBusy = false }
            }
        }
        fun diagnose(profile: NativeProfile?, tags: List<String>, stun: Boolean = false) {
            if (diagnosisBusy) return
            diagnosisBusy = true
            scope.launch {
                try {
                    val check = withContext(Dispatchers.IO) {
                        callDiagnostics(this@MainActivity, current, profile,
                            if (stun) "diagnostic-stun" else "diagnostic-latency", tags, prefs.probeUrl, selectedTag)
                    }
                    if (stun) {
                        diagnosisResult = "STUN / NAT" to buildString {
                            appendLine(term(R.string.nx_65379017df11, check.optString("address")))
                            appendLine(term(R.string.nx_15cb798bb941, check.optInt("latency")))
                            if (check.optBoolean("supported")) {
                                fun behavior(value: Int) = when (value) {
                                    1 -> term(R.string.nx_427d7b0b06f7); 2 -> term(R.string.nx_9ef563496bff); 3 -> term(R.string.nx_d42dd3c1c049); else -> term(R.string.nx_4d8c1c5b4283)
                                }
                                appendLine(term(R.string.nx_e7016c14e5c4, behavior(check.optInt("mapping"))))
                                append(term(R.string.nx_55e747dfd549, behavior(check.optInt("filtering"))))
                            } else append(term(R.string.nx_203f6e7ec945))
                        }
                    } else {
                        val results = tags.associateWith { if (check.isNull(it)) null else check.getInt(it) }
                        val id = profile?.id.orEmpty()
                        groupDelays = groupDelays + (id to (groupDelays[id].orEmpty() + results))
                        if (tags.size == 1) say(results.values.single()?.let { term(R.string.nx_5efc7304fdf1, it) } ?: term(R.string.nx_66fa75dd6e3a))
                        else say(term(R.string.nx_3e220eaae585, results.count { it.value != null }, tags.size))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) { say(term(R.string.nx_c8159f690ce2)) }
                finally { diagnosisBusy = false }
            }
        }
        var trafficSummary by remember { mutableStateOf(TrafficSummary()) }
        LaunchedEffect(prefs.profile, prefs.node) {
            while (true) {
                trafficSummary = withContext(Dispatchers.IO) {
                    runCatching { readTraffic(this@MainActivity, prefs.profile, prefs.node) }.getOrDefault(TrafficSummary())
                }
                delay(3_000)
            }
        }
        fun <T> set(key: Preferences.Key<T>, value: T) {
            scope.launch { settings.edit { it[key] = value } }
        }
        suspend fun checkRouteReferences(profile: NativeProfile, tag: String? = null) {
            val routes = ProfilesDatabase.get(this@MainActivity).routing().rules()
            val targets = routes.filter { it.action == "node" }.map { it.outbound } +
                prefs.defaultNode.takeIf { prefs.defaultRoute == "node" }.orEmpty()
            require(targets.none { value ->
                if (value.startsWith("{")) HopRef.read(value)?.let { it.profile == profile.id && (tag == null || tag == it.node) } == true
                else if (tag == null) value in profile.tags() else value == tag
            })
        }
        fun choose(profile: NativeProfile, tag: String) {
            scope.launch {
                if (!profile.full && current.phase == "running" && prefs.profile == profile.id && tag != prefs.node) {
                    val applied = withContext(Dispatchers.IO) {
                        runCatching { TunnelService.selectNode(this@MainActivity, profile.id, tag) }.getOrDefault(false)
                    }
                    say(if (applied) term(R.string.nx_0cb24e03a49e) else term(R.string.nx_08de2e86f3cd))
                }
                settings.edit { it[profileKey] = profile.id; it[nodeKey] = tag }
            }
        }
        fun persist(value: String, into: String = importTarget) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val direct = runCatching { parseNativeProfile(value) }.getOrNull()
                        val known = profilesDao.allProfiles()
                        fun validate(item: NativeProfile, tag: String) {
                            Libbox.checkConfig(configForProfile(item, tag, known) {
                                generateBuiltInConfig(Settings(mode = prefs.mode)) { error("No preset") }
                            })
                        }
                        val input = if (direct?.full == true) null else {
                            val converted = parseSubscriptionInput(value)
                            isolateUnsupportedNodes(converted) { bundle ->
                                val candidate = parseNativeProfile(bundle.toString())
                                validate(candidate, candidate.tags().first())
                            }
                        }
                        val parsed = input?.let { parseNativeProfile(it.bundle.toString()) } ?: requireNotNull(direct)
                        val target = if (into.isEmpty() || parsed.full) null
                            else requireNotNull(profilesDao.profile(into)).also { require(profilesDao.source(into) == null) }
                        val profile = if (target == null) parsed else appendGroup(target, parsed)
                        val first = parsed.tags().firstOrNull().orEmpty()
                        if (target != null || parsed.full) validate(profile, first)
                        if (target == null) profilesDao.add(profile)
                        else check(profilesDao.replaceNodeDocument(profile.id, target.document, profile.document) == 1)
                        SubscriptionResult(profile, first, input?.problems ?: 0)
                    }
                }.onSuccess { result ->
                    viewedGroup = result.profile.id
                    choose(result.profile, result.selected)
                    say(if (result.skipped == 0) term(R.string.nx_7f0d4a12a643)
                        else term(R.string.nx_f2f8c4c7856a, result.skipped))
                }.onFailure { say(term(R.string.nx_332d33b2c685)) }
            }
        }
        fun refresh(source: SubscriptionSource, name: String? = null) {
            if (subscriptionBusy) return
            subscriptionBusy = true
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { subscriptions.refresh(source, name, prefs, existing = name == null) }
                    if (name != null) runCatching { SubscriptionSchedule.apply(this@MainActivity, source) }
                        .onFailure { say(term(R.string.nx_9d2d0116ee00)) }
                    if (name != null || prefs.profile == result.profile.id) {
                        settings.edit { current ->
                            if (name != null || (current[profileKey] == prefs.profile && current[nodeKey] == prefs.node)) {
                                current[profileKey] = result.profile.id
                                current[nodeKey] = result.selected
                            }
                        }
                    }
                    say(if (result.skipped == 0) term(R.string.nx_2d4a0979485a)
                        else term(R.string.nx_b90b05df4e3c, result.skipped))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    say(term(R.string.nx_4b1cd8539d17))
                } finally { subscriptionBusy = false }
            }
        }
        fun start(mode: String) {
            runCatching {
                startForegroundService(Intent(this, TunnelService::class.java)
                    .setAction(TunnelService.ACTION_START).putExtra("mode", mode))
            }.onFailure { pending = false; say(term(R.string.nx_5e9cc9633e50)) }
        }
        val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            waitingForPermission = false
            if (it.resultCode == RESULT_OK) start("vpn")
            else { pending = false; say(term(R.string.nx_17ba5acd9e78)) }
        }
        val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        val importQr = rememberLauncherForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
            result.contents?.let { persist(it) }
        }
        val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                runCatching { readFile(uri) }.onSuccess { persist(it) }.onFailure { say(term(R.string.nx_585ff4f9deaa)) }
            }
        }
        val exportGroup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val id = exportTarget
            if (uri != null) scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val value = requireNotNull(profilesDao.profile(id))
                        requireNotNull(contentResolver.openOutputStream(uri, "wt")).use {
                            val document = if (value.chainLanding.isEmpty()) value.document
                                else runtimeNodes(value, profilesDao.allProfiles()).toString()
                            it.write(document.toByteArray(Charsets.UTF_8))
                        }
                    }
                }.onSuccess { say(term(R.string.group_exported)) }.onFailure { say(term(R.string.group_export_failed)) }
            }
        }
        LaunchedEffect(Unit) {
            val recovered = withContext(Dispatchers.IO) { runCatching { recoverInterruptedRestore(this@MainActivity) }.isSuccess }
            if (!recovered) {
                say(term(R.string.nx_1fafe227d9bc))
                return@LaunchedEffect
            }
            if (!attemptedAutoOpen) {
                attemptedAutoOpen = true
                val saved = settingsFlow.first()
                if (saved.autoOnOpen) withContext(Dispatchers.IO) {
                    val running = runCatching { TunnelService.state(this@MainActivity) }.getOrDefault(RunningState())
                    if (running.phase in setOf("stopped", "error")) runCatching { startSavedConnection(this@MainActivity) }
                }
            }
        }
        LaunchedEffect(Unit) {
            var idleTicks = 0
            while (true) {
                current = withContext(Dispatchers.IO) { runCatching { TunnelService.state(this@MainActivity) }.getOrDefault(RunningState()) }
                if (pending && !waitingForPermission) {
                    if (current.phase != "stopped") idleTicks = 0 else idleTicks++
                    if (current.phase in setOf("running", "error") || idleTicks > 6) pending = false
                } else idleTicks = 0
                delay(1_000)
            }
        }
        val dark = when (prefs.appearance) {
            "dark", "black" -> true
            "light" -> false
            else -> isSystemInDarkTheme()
        }
        val colors = when {
            prefs.appearance == "black" -> darkColorScheme(primary = Color(0xFFC5C3F8), background = Color.Black, surface = Color.Black)
            prefs.dynamic && Build.VERSION.SDK_INT >= 31 ->
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            dark -> darkColorScheme(primary = Color(0xFFC5C3F8), background = Color(0xFF14141D), surface = Color(0xFF1B1B27))
            else -> lightColorScheme(primary = Color(0xFF55578B), primaryContainer = Color(0xFFE3E1FF), background = Color(0xFFFAF8FF))
        }
        val titles = listOf(term(R.string.nx_203c08e0d44a), term(R.string.nx_2410d860f093), term(R.string.nx_b9670c85a4ab), term(R.string.nx_df3d58c7d84b))
        val icons = listOf(Icons.Default.Home, Icons.AutoMirrored.Filled.List, Icons.Default.Share, Icons.Default.Settings)
        MaterialTheme(colorScheme = colors) {
            Scaffold(
                topBar = { TopAppBar(title = { Text(if (page == 0) "Nbox" else titles[page]) }) },
                bottomBar = {
                    NavigationBar {
                        titles.forEachIndexed { index, title ->
                            NavigationBarItem(selected = page == index, onClick = { page = index },
                                icon = { Icon(icons[index], contentDescription = null) }, label = { Text(title) })
                        }
                    }
                },
                snackbarHost = { SnackbarHost(messages) },
            ) { padded ->
                Column(Modifier.padding(padded).fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (page) {
                        0 -> {
                            val connected = current.phase == "running"
                            val active = connected || current.phase in setOf("starting", "stopping") || pending
                            val primary = if (connected) term(R.string.nx_5be0323e8adc) else when {
                                current.phase == "stopping" -> term(R.string.nx_b8d23e667305)
                                active -> term(R.string.nx_694186911ae3)
                                else -> term(R.string.nx_3d52574ce150)
                            }
                            ElevatedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(primary, style = MaterialTheme.typography.headlineSmall)
                                    val directTitle = term(R.string.nx_3806f58b8fd0)
                                    val configuredTitle = selectedTitle ?: directTitle
                                    val runningTitle = current.nodeLabel.ifEmpty { directTitle }
                                    Text(if (connected) runningTitle else configuredTitle)
                                    if (connected && configuredTitle != runningTitle) {
                                        Text(term(R.string.next_connection_node, configuredTitle))
                                    }
                                    if (connected) Text(term(R.string.nx_d995b8a3946b, (SystemClock.elapsedRealtime() - current.started) / 1000))
                                    if (current.error.isNotEmpty()) Text(current.error, color = MaterialTheme.colorScheme.error)
                                    Button(
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                                        enabled = configLoaded && current.phase != "stopping" && (!pending || connected || current.phase == "starting"),
                                        onClick = {
                                            if (active) {
                                                pending = false
                                                runCatching {
                                                    startService(Intent(this@MainActivity, TunnelService::class.java).setAction(TunnelService.ACTION_STOP))
                                                }.onFailure { say(term(R.string.nx_b18737a7331b)) }
                                            } else {
                                                pending = true
                                                scope.launch {
                                                    runCatching {
                                                        withContext(Dispatchers.IO) {
                                                            val spec = freshRuntimeSpec(this@MainActivity)
                                                            writeRunSpec(this@MainActivity, spec)
                                                            configMode(spec.config)
                                                        }
                                                    }.onFailure { pending = false; say(term(R.string.nx_ef18289d2e20)) }
                                                        .onSuccess { mode ->
                                                            val intent = if (mode == "vpn") VpnService.prepare(this@MainActivity) else null
                                                            if (intent != null) {
                                                                waitingForPermission = true
                                                                vpnPermission.launch(intent)
                                                            } else start(mode)
                                                        }
                                                }
                                            }
                                        }) { Text(if (active) term(R.string.nx_f33ac04eece6) else if (selected == null) term(R.string.nx_535ef4525280) else term(R.string.nx_a5574109f020)) }
                                    OutlinedButton(enabled = !active && !completeConfig, onClick = { chooseMode = true }) {
                                        val mode = current.mode.ifEmpty { prefs.mode }
                                        Text(if (mode == "vpn") term(R.string.nx_0f0e2295ab54) else term(R.string.local_proxy_with_port, prefs.vpnOptions.localPort))
                                    }
                                }
                            }
                            ElevatedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                    Text(term(R.string.nx_fbed46d26a5a), style = MaterialTheme.typography.titleMedium)
                                    if (current.traffic) {
                                        Text(term(R.string.nx_aee9a69eeda5, bytes(current.down), bytes(current.up)))
                                        Text(term(R.string.nx_327714b5f5e6, bytes(current.downTotal + current.upTotal)))
                                    } else Text(term(R.string.nx_ec87ccf40b1a))
                                    Text(term(R.string.nx_463268bbefd8, bytes(trafficSummary.all.up), bytes(trafficSummary.all.down)))
                                    Text(term(R.string.nx_83db425395da, bytes(trafficSummary.direct.up), bytes(trafficSummary.direct.down)))
                                    if (prefs.recordNode && selected?.full == false && selectedTag.isNotBlank())
                                        Text(term(R.string.nx_74360088d3ba, bytes(trafficSummary.node.up), bytes(trafficSummary.node.down)))
                                    OutlinedButton(onClick = { manageConnections = true }) { Text(term(R.string.nx_3726bcb6903f)) }
                                    if (selected?.full != true && (selected == null || selectedTag.isNotBlank()))
                                        OutlinedButton(enabled = !diagnosisBusy,
                                            onClick = { diagnose(selected, listOf(if (selected == null) "direct" else selectedTag)) }) {
                                            Text(term(R.string.nx_200f465659c1))
                                        }
                                }
                            }
                        }
                        1 -> {
                            Text(term(R.string.nx_3627353a53c2), style = MaterialTheme.typography.titleLarge)
                            Text(term(R.string.nx_108cd955263b))
                            if (groups.isNotEmpty()) Choice(term(R.string.visible_group), view?.id.orEmpty(),
                                groups.map { it.id to it.name }) { viewedGroup = it; listNode = ""; groupSearch = "" }
                            val targetChoices = listOf("" to term(R.string.new_group)) + localGroups.map { it.id to it.name }
                            Choice(term(R.string.import_target), importTarget, targetChoices) { importTarget = it }
                            OutlinedButton(onClick = {
                                editGroup = NativeProfile(name = "", document = "{}", full = false)
                            }) { Text(term(R.string.add_local_group)) }
                            Button(onClick = {
                                importFile.launch(arrayOf("application/json", "application/octet-stream", "text/plain",
                                    "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml"))
                            }) { Text(term(R.string.nx_3cee1d8c9c03)) }
                            OutlinedButton(onClick = { paste = true }) { Text(term(R.string.nx_bf093ead1f1b)) }
                            OutlinedButton(enabled = !subscriptionBusy, onClick = { subscriptionDialog = true }) { Text(term(R.string.nx_9a42957611fe)) }
                            OutlinedButton(enabled = groups.any { !it.full && it.chainLanding.isEmpty() && it.tags().isNotEmpty() },
                                onClick = { chainDraft = NativeProfile(name = "", document = "{}", full = false) }) {
                                Text(term(R.string.add_chain_node))
                            }
                            OutlinedButton(onClick = { nodeEdit = newDraft(localGroups.firstOrNull { it.id == importTarget }) }) { Text(term(R.string.nx_307728d161f2)) }
                            OutlinedButton(onClick = {
                                importQr.launch(com.journeyapps.barcodescanner.ScanOptions().apply {
                                    setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                                    setPrompt(term(R.string.nx_5152296f333b))
                                    setBeepEnabled(false)
                                })
                            }) { Text(term(R.string.nx_ac78fcc82ee5)) }
                            if (profileList?.isEmpty() == true) Text(term(R.string.nx_4e625a265571))
                            if (groups.any { !it.full && it.tags().isNotEmpty() }) {
                                OutlinedButton(enabled = !diagnosisBusy, onClick = { probeGroups(groups.filterNot { it.full }) }) {
                                    Text(term(R.string.test_all_nodes))
                                }
                            }
                            listOfNotNull(view).forEach { profile ->
                                val groupIndex = groups.indexOf(profile)
                                val tags = remember(profile.document, profile.full) { runCatching { profile.tags() }.getOrDefault(emptyList()) }
                                ElevatedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(profile.name, style = MaterialTheme.typography.titleMedium)
                                        Row {
                                            TextButton(onClick = { editGroup = profile }) { Text(term(R.string.nx_b2617bf9ae66)) }
                                            TextButton(enabled = groupIndex > 0, onClick = {
                                                val other = profileList.orEmpty().getOrNull(groupIndex - 1)
                                                if (other != null) scope.launch {
                                                    runCatching { profilesDao.reorder(profile.id, other.id) }.onFailure { say(term(R.string.nx_05739879534d)) }
                                                }
                                            }) { Text(term(R.string.nx_a3e5bc3a95ff)) }
                                            TextButton(enabled = groupIndex < profileList.orEmpty().lastIndex, onClick = {
                                                val other = profileList.orEmpty().getOrNull(groupIndex + 1)
                                                if (other != null) scope.launch {
                                                    runCatching { profilesDao.reorder(profile.id, other.id) }.onFailure { say(term(R.string.nx_05739879534d)) }
                                                }
                                            }) { Text(term(R.string.nx_91f5ebbf2e13)) }
                                        }
                                        if (profile.full || tags.isNotEmpty()) TextButton(onClick = {
                                            runCatching {
                                            exportTarget = profile.id
                                            exportGroup.launch("Nbox-nodes.json")
                                            }.onFailure { say(term(R.string.group_export_failed)) }
                                        }) { Text(term(R.string.export_group)) }
                                        val source = sources.firstOrNull { it.id == profile.id }
                                        if (source != null) {
                                            val used = (source.upload ?: 0L).coerceAtMost(Long.MAX_VALUE - (source.download ?: 0L)) + (source.download ?: 0L)
                                            if (source.total != null) Text(term(R.string.nx_e20c1fc7a931, bytes(used), bytes(source.total)))
                                            if (source.expiresAt != null && source.expiresAt in 1..253402300799L) {
                                                val date = java.text.DateFormat.getDateInstance().format(java.util.Date(source.expiresAt * 1000))
                                                Text(term(R.string.nx_7eafd5e95ead, date))
                                            }
                                            TextButton(enabled = !subscriptionBusy, onClick = { refresh(source) }) { Text(term(R.string.nx_3db799cd9211)) }
                                            TextButton(enabled = !subscriptionBusy, onClick = { editSubscription = profile to source }) {
                                                Text(term(R.string.edit_subscription))
                                            }
                                        }
                                        if (profile.full) TextButton(onClick = { choose(profile, "") }) {
                                            Text(if (selected?.id == profile.id) term(R.string.nx_f86d466fd135) else term(R.string.nx_26f4d3f413c7))
                                        }
                                        else if (tags.isNotEmpty()) {
                                            OutlinedTextField(groupSearch, { groupSearch = it }, Modifier.fillMaxWidth(),
                                                singleLine = true, label = { Text(term(R.string.search_nodes)) })
                                            val delays = groupDelays[profile.id].orEmpty()
                                            Choice(term(R.string.node_sort), sortMode, listOf(
                                                "saved" to term(R.string.node_sort_saved), "delay" to term(R.string.node_sort_delay),
                                                "name" to term(R.string.node_sort_name))) { sortMode = it }
                                            val visibleTags = remember(profile.document, groupSearch, sortMode, delays) {
                                                val types = nodeDescriptors(profile)
                                                val query = groupSearch.trim()
                                                val matching = tags.filter { tag -> query.isEmpty() || tag.contains(query, ignoreCase = true) ||
                                                    types[tag]?.first?.contains(query, true) == true }
                                                when (sortMode) {
                                                    "delay" -> matching.sortedBy { delays[it] ?: Int.MAX_VALUE }
                                                    "name" -> java.text.Collator.getInstance().let { c -> matching.sortedWith { a, b -> c.compare(a, b) } }
                                                    else -> matching
                                                }
                                            }
                                            Text(term(R.string.visible_node_count, visibleTags.size))
                                            if (visibleTags.isNotEmpty()) NodeList(profile, visibleTags,
                                                if (selected?.id == profile.id) selectedTag else "",
                                                delays,
                                                prefs.showServer) { tag -> listNode = tag; choose(profile, tag) }
                                            val testNode = listNode.takeIf { it in tags } ?:
                                                selectedTag.takeIf { selected?.id == profile.id && it in tags } ?: tags.first()
                                            if (prefs.showServer) {
                                                val address = remember(profile.document, testNode) {
                                                    runCatching {
                                                        val node = editableNode(profile, testNode).raw
                                                        node.optString("server").takeIf(String::isNotEmpty)?.let { host ->
                                                            val port = node.optInt("server_port")
                                                            if (port in 1..65535) "$host:$port" else host
                                                        }
                                                    }.getOrNull()
                                                }
                                                if (address != null) Text(address)
                                            }
                                            TextButton(onClick = {
                                                runCatching {
                                                    if (profile.chainLanding.isNotEmpty()) runtimeNodes(profile, groups).toString()
                                                    else shareUri(profile, testNode) ?: shareDocument(profile, testNode)
                                                }.onSuccess { shareNode = it }
                                                    .onFailure { say(term(R.string.nx_be8d00a35719)) }
                                            }) { Text(term(R.string.nx_72164ffbd077)) }
                                            Row {
                                                TextButton(enabled = !diagnosisBusy, onClick = { diagnose(profile, listOf(testNode)) }) {
                                                    Text(term(R.string.nx_0a70368b56fb))
                                                }
                                                TextButton(enabled = !diagnosisBusy, onClick = { probeGroups(listOf(profile)) }) {
                                                    Text(term(R.string.nx_218f07d9b068))
                                                }
                                            }
                                            if (testNode in delays) Text(term(R.string.nx_addce5b8ceb2, delays[testNode]?.let { "$it ms" } ?: term(R.string.nx_8fec97c85043)))
                                            if (tags.size > 1) Row {
                                                for ((step, label) in listOf(-1 to term(R.string.nx_b472dd0e7655), 1 to term(R.string.nx_191b9d0888ed))) {
                                                    TextButton(onClick = {
                                                        scope.launch {
                                                            runCatching {
                                                                val nodeList = changeNodeOrder(profile, testNode, step)
                                                                check(profilesDao.replaceNodeDocument(profile.id, profile.document, nodeList.document) == 1)
                                                            }.onFailure { say(term(R.string.nx_f3ba088ee7ef)) }
                                                        }
                                                    }) { Text(label) }
                                                }
                                            }
                                            if (profile.chainLanding.isEmpty() && (source == null || tags.size > 1)) TextButton(onClick = { removeNode = profile to testNode }) {
                                                Text(term(R.string.nx_685e2d0bf82f))
                                            }
                                            TextButton(onClick = {
                                                if (profile.chainLanding.isNotEmpty()) chainDraft = profile
                                                else runCatching { editableNode(profile, testNode) }.onSuccess { nodeEdit = it }
                                                    .onFailure { say(term(R.string.nx_6f0dc1cdad87)) }
                                            }) { Text(term(R.string.nx_b4f100083fa4)) }
                                        }
                                        var confirmDelete by remember(profile.id) { mutableStateOf(false) }
                                        TextButton(onClick = { confirmDelete = true }) { Text(term(R.string.nx_6135d4159e89)) }
                                        if (confirmDelete) AlertDialog(
                                            onDismissRequest = { confirmDelete = false }, title = { Text(term(R.string.nx_972ebe291d84)) },
                                            confirmButton = { TextButton(onClick = {
                                                confirmDelete = false
                                                scope.launch {
                                                    runCatching { checkRouteReferences(profile); profilesDao.removeGroup(profile) }.onSuccess {
                                                        settings.edit { if (it[profileKey] == profile.id) { it.remove(profileKey); it.remove(nodeKey) } }
                                                        if (source != null) runCatching { SubscriptionSchedule.cancel(this@MainActivity, profile.id) }
                                                        say(term(R.string.nx_7849afb58157))
                                                    }.onFailure { say(term(R.string.nx_d1fc5ff3c08c)) }
                                                }
                                            }) { Text(term(R.string.nx_6135d4159e89)) } },
                                            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(term(R.string.nx_2cd0f3be8738)) } }
                                        )
                                    }
                                }
                            }
                        }
                        2 -> {
                            RoutingPanel(
                                prefs, completeConfig, groups.filterNot { it.full }.flatMap { group ->
                                    group.tags().map { tag -> HopRef(group.id, tag).token() to "${group.name} · $tag" }
                                },
                                { set(blockQuicKey, it) }, { set(blockAdsKey, it) },
                                { set(presetRoutesKey, it) }, { set(sniffKey, it) },
                                { action, node -> scope.launch { settings.edit { it[defaultRouteKey] = action; it[defaultRouteNodeKey] = node } } },
                                ::say,
                            )
                        }
                        else -> {
                            Text("DNS", style = MaterialTheme.typography.titleLarge)
                            Text(term(R.string.nx_d025ecdeab4c))
                            DnsPanel(prefs, { set(remoteDnsKey, it) }, { set(directDnsKey, it) },
                                { set(dnsStrategyKey, it) }, { set(directDnsStrategyKey, it) }, { set(serverDnsStrategyKey, it) },
                                { set(dnsRouteLinkKey, it) }, { set(fakeIpKey, it) }, { set(cacheKey, it) },
                                { ipv4, ipv6 -> scope.launch { settings.edit { it[fakeIp4Key] = ipv4; it[fakeIp6Key] = ipv6 } } })
                            HorizontalDivider()
                            Text("VPN", style = MaterialTheme.typography.titleLarge)
                            VpnPanel(prefs.vpnOptions, completeConfig, { set(vpnOptionsKey, it.toJson()) }, ::say)
                            OptionSwitch(term(R.string.nx_c61f74d6fed2), term(R.string.nx_2c7dcb3c6530), prefs.autoStart) {
                                set(autoStartKey, it)
                            }
                            OptionSwitch(term(R.string.connect_on_open), term(R.string.connect_on_open_help), prefs.autoOnOpen) { set(autoOnOpenKey, it) }
                            OptionSwitch(term(R.string.notification_groups), term(R.string.applies_on_connect), prefs.notifyGroup) { set(notifyGroupKey, it) }
                            OptionSwitch(term(R.string.notification_direct), term(R.string.applies_on_connect), prefs.notifyDirect) { set(notifyDirectKey, it) }
                            OptionSwitch(term(R.string.record_node_totals), term(R.string.applies_on_connect), prefs.recordNode) { set(recordNodeKey, it) }
                            OptionSwitch(term(R.string.show_server_addresses), term(R.string.show_server_addresses_help), prefs.showServer) { set(showServerKey, it) }
                            OutlinedButton(onClick = {
                                runCatching { startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) }
                                    .onFailure { say(term(R.string.nx_1bb410635a27)) }
                            }) { Text(term(R.string.nx_82fbd350d5c0)) }
                            HorizontalDivider()
                            Text(term(R.string.nx_86a63f23a076), style = MaterialTheme.typography.titleLarge)
                            Choice(term(R.string.nx_788db1cfec2a), prefs.appearance, listOf("system" to term(R.string.nx_217cfe7db1e3), "light" to term(R.string.nx_aa0819dfc4d8),
                                "dark" to term(R.string.nx_a6b75d068032), "black" to term(R.string.nx_089fb48d4419))) { set(appearanceKey, it) }
                            if (Build.VERSION.SDK_INT >= 31) OptionSwitch(term(R.string.nx_93a9272bb6f3), term(R.string.nx_d16046ec4a20), prefs.dynamic) { set(dynamicKey, it) }
                            if (Build.VERSION.SDK_INT >= 33) OutlinedButton(onClick = {
                                runCatching {
                                    startActivity(Intent(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS,
                                        Uri.parse("package:$packageName")))
                                }.onFailure { say(term(R.string.language_unavailable)) }
                            }) { Text(term(R.string.application_language)) }
                            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                OutlinedButton(onClick = { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text(term(R.string.nx_89316df95186)) }
                            }
                            HorizontalDivider()
                            Text(term(R.string.nx_a5dc9a1212ba), style = MaterialTheme.typography.titleLarge)
                            OutlinedButton(enabled = !diagnosisBusy, onClick = { diagnose(selected, emptyList(), stun = true) }) {
                                Text(term(R.string.nx_69fbcac12c52))
                            }
                            OutlinedButton(onClick = { editProbeUrl = true }) { Text(term(R.string.probe_url)) }
                            BackupPanel(current.phase in setOf("starting", "running", "stopping"), ::say)
                            HorizontalDivider()
                            AppToolsPanel(prefs.logLevel, { set(logLevelKey, it) }, ::say)
                            ClashPanel(prefs, completeConfig, ::say)
                            Text(term(R.string.nx_31162e1e3835))
                            Text("sing-box ${remember { Libbox.version() }}")
                        }
                    }
                }
            }
            if (chooseMode) {
                AlertDialog(onDismissRequest = { chooseMode = false }, title = { Text(term(R.string.nx_ebfdc49079d9)) },
                    text = { Column {
                        TextButton(onClick = { set(modeKey, "vpn"); chooseMode = false }) { Text("VPN") }
                        TextButton(onClick = { set(modeKey, "proxy"); chooseMode = false }) { Text(term(R.string.nx_1cf11a4d597c)) }
                    } }, confirmButton = { TextButton(onClick = { chooseMode = false }) { Text(term(R.string.nx_2cd0f3be8738)) } })
            }
            if (editProbeUrl) {
                var value by remember { mutableStateOf(prefs.probeUrl) }
                val valid = runCatching { checkedProbeUrl(value) }.getOrNull()
                AlertDialog(onDismissRequest = { editProbeUrl = false }, title = { Text(term(R.string.probe_url)) },
                    text = { OutlinedTextField(value, { value = it }, singleLine = true, label = { Text(term(R.string.probe_url_hint)) }) },
                    confirmButton = {
                        TextButton(enabled = valid != null, onClick = { set(probeUrlKey, requireNotNull(valid)); editProbeUrl = false }) {
                            Text(term(R.string.nx_a3030bf8f16d))
                        }
                    }, dismissButton = {
                        TextButton(onClick = { editProbeUrl = false }) { Text(term(R.string.nx_2cd0f3be8738)) }
                    })
            }
            shareNode?.let { ShareNodeDialog(it) { shareNode = null } }
            diagnosisResult?.let { (title, body) ->
                AlertDialog(onDismissRequest = { diagnosisResult = null }, title = { Text(title) }, text = { Text(body) },
                    confirmButton = { TextButton(onClick = { diagnosisResult = null }) { Text(term(R.string.nx_c0b3fbff51cc)) } })
            }
            if (manageConnections) ConnectionPanel({ manageConnections = false }, ::say)
            chainDraft?.let { original ->
                StandaloneChainDialog(original, groups) { edited ->
                    if (edited == null) chainDraft = null else scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val known = profilesDao.allProfiles()
                                val tag = edited.tags().single()
                                val config = configForProfile(edited, tag, known) {
                                    generateBuiltInConfig(Settings(mode = prefs.mode)) { error("No preset") }
                                }
                                Libbox.checkConfig(config)
                                if (original.chainLanding.isEmpty()) profilesDao.add(edited)
                                else check(profilesDao.update(edited) == 1)
                            }
                        }.onSuccess {
                            chainDraft = null; viewedGroup = edited.id
                            choose(edited, edited.tags().single())
                            say(term(R.string.nx_99714dfb8e27))
                        }.onFailure { say(term(R.string.nx_69d0ad5735b3)) }
                    }
                }
            }
            editGroup?.let { profile ->
                GroupEditDialog(profile, profileList.orEmpty(), { editGroup = null }) { edited ->
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val existing = profilesDao.profile(edited.id)
                                if (!edited.full && edited.tags().isNotEmpty()) {
                                    val chosen = selectedTag.takeIf { it in edited.tags() } ?: edited.tags().first()
                                    Libbox.checkConfig(configForProfile(edited, chosen, profilesDao.allProfiles()) {
                                        generateBuiltInConfig(Settings(mode = prefs.mode)) { error("No preset") }
                                    })
                                }
                                if (existing == null) {
                                    check(profile.name.isEmpty())
                                    profilesDao.add(edited)
                                } else check(profilesDao.editGroup(edited.id, edited.name, edited.frontHop, edited.landingHop, edited.useSelector) == 1)
                            }
                        }.onSuccess { viewedGroup = edited.id; editGroup = null; say(term(R.string.nx_99cd0aedc407)) }
                            .onFailure { say(term(R.string.nx_ad13f64ef616)) }
                    }
                }
            }
            removeNode?.let { (profile, tag) ->
                AlertDialog(onDismissRequest = { removeNode = null }, title = { Text(term(R.string.nx_59d342287d48)) },
                    text = { Text(term(R.string.nx_34d46df91049, tag)) },
                    confirmButton = { TextButton(onClick = {
                        removeNode = null
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    checkRouteReferences(profile, tag)
                                    val ref = HopRef(profile.id, tag)
                                    require(profilesDao.allProfiles().none { ref in it.referencedHops() })
                                    val last = profile.tags().size == 1
                                    require(!last || profilesDao.source(profile.id) == null)
                                    val updated = if (last) profile.copy(document = "{}") else removeNativeNode(profile, tag)
                                    check(profilesDao.replaceNodeDocument(profile.id, profile.document, updated.document) == 1)
                                    updated
                                }
                            }.onSuccess { updated ->
                                settings.edit {
                                    if (it[profileKey] == profile.id && it[nodeKey] == tag) {
                                        val next = updated.tags().firstOrNull()
                                        if (next == null) { it.remove(profileKey); it.remove(nodeKey) }
                                        else it[nodeKey] = next
                                    }
                                }
                                say(term(R.string.nx_34e0640b5127))
                            }.onFailure { say(term(R.string.nx_f358c3260052)) }
                        }
                    }) { Text(term(R.string.nx_2f9daa828907)) } },
                    dismissButton = { TextButton(onClick = { removeNode = null }) { Text(term(R.string.nx_2cd0f3be8738)) } })
            }
            nodeEdit?.let { draft ->
                NodeEditor(draft, { nodeEdit = null }) { raw ->
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val edited = replaceNode(draft, raw)
                                val tag = raw.getString("tag")
                                val config = configForProfile(edited, tag, profilesDao.allProfiles()) {
                                    generateBuiltInConfig(Settings(mode = prefs.mode)) { error("No preset") }
                                }
                                Libbox.checkConfig(config)
                                if (draft.profile == null) profilesDao.add(edited)
                                else {
                                    check(profilesDao.replaceNodeDocument(edited.id, draft.profile.document, edited.document) == 1)
                                }
                                edited to tag
                            }
                        }.onSuccess { (profile, tag) ->
                            nodeEdit = null
                            if (draft.tag == null) { viewedGroup = profile.id; choose(profile, tag) }
                            say(term(R.string.nx_99714dfb8e27))
                        }.onFailure { say(term(R.string.nx_69d0ad5735b3)) }
                    }
                }
            }
            if (subscriptionDialog) SubscriptionDialog(onDismiss = { subscriptionDialog = false }) { name, uri, agent, connected, interval, pin, mode, dedup, untrusted ->
                runCatching { subscriptions.source(name.trim(), uri, agent, connected, interval, pin, mode, dedup, untrusted) }.onSuccess {
                    subscriptionDialog = false
                    refresh(it, name.trim())
                }.onFailure { say(term(R.string.nx_f41061fc8540)) }
            }
            editSubscription?.let { (profile, existing) ->
                SubscriptionDialog(initial = existing, initialName = profile.name, onDismiss = { editSubscription = null }) {
                    name, uri, agent, connected, interval, pin, mode, dedup, untrusted ->
                    scope.launch {
                        try {
                            val updated = withContext(Dispatchers.IO) {
                                subscriptions.edit(existing, name.trim(), uri, agent, connected, interval, pin, mode, dedup, untrusted)
                            }
                            editSubscription = null
                            runCatching { SubscriptionSchedule.apply(this@MainActivity, updated) }
                                .onSuccess { say(term(R.string.subscription_settings_saved)) }
                                .onFailure { say(term(R.string.nx_9d2d0116ee00)) }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { say(term(R.string.subscription_settings_invalid)) }
                    }
                }
            }
            if (paste) AlertDialog(onDismissRequest = { paste = false; pasted = "" },
                title = { Text(term(R.string.nx_224c6b626416)) }, text = {
                    OutlinedTextField(value = pasted, onValueChange = { pasted = it }, maxLines = 8, label = { Text(term(R.string.nx_b14ca803ccbd)) })
                }, confirmButton = {
                    TextButton(enabled = pasted.isNotBlank(), onClick = {
                        val value = pasted
                        paste = false
                        pasted = ""
                        persist(value)
                    }) { Text(term(R.string.nx_48ec115b48aa)) }
                }, dismissButton = { TextButton(onClick = { paste = false; pasted = "" }) { Text(term(R.string.nx_2cd0f3be8738)) } })
        }
    }
}


private val subscriptionIntervals get() = listOf("0" to term(R.string.nx_3fd47edce45b), "6" to term(R.string.nx_f65d1130354c), "12" to term(R.string.nx_796225b96c1e),
    "24" to term(R.string.nx_eea1694c235b), "48" to term(R.string.nx_60fc45bbf914), "168" to term(R.string.nx_92845d3b531d))

@Composable
private fun SubscriptionDialog(initial: SubscriptionSource? = null, initialName: String = "",
    onDismiss: () -> Unit, confirm: (String, String, String, Boolean, Long, String, String, Boolean, Boolean) -> Unit,
) {
    // Keep subscription links, Basic credentials, and pins out of Android's saved-instance state.
    var name by remember(initial) { mutableStateOf(initialName) }
    var url by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    var agent by remember(initial) { mutableStateOf(initial?.userAgent.orEmpty()) }
    var connected by remember(initial) { mutableStateOf(initial?.connectedOnly ?: false) }
    var interval by remember(initial) { mutableStateOf((initial?.autoHours ?: 0L).toString()) }
    var mode by remember(initial) { mutableStateOf(initial?.downloadMode ?: "auto") }
    var dedup by remember(initial) { mutableStateOf(initial?.deduplicate ?: true) }
    var pin by remember(initial) { mutableStateOf(initial?.sha256Pin.orEmpty()) }
    var untrusted by remember(initial) { mutableStateOf(initial?.allowUntrusted == true) }
    var confirmUntrusted by remember(initial) { mutableStateOf(false) }
    var advanced by remember(initial) { mutableStateOf(!initial?.sha256Pin.isNullOrEmpty() || untrusted) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(term(if (initial == null) R.string.nx_fa9d1a2012dc else R.string.edit_subscription)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name, { name = it }, label = { Text(term(R.string.nx_d7e266bdc806)) }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text(term(R.string.nx_24c5cddfb643)) }, singleLine = true)
                OutlinedTextField(agent, { agent = it }, label = { Text(term(R.string.nx_5c41924d5610)) }, singleLine = true)
                Choice(term(R.string.subscription_download_mode), mode,
                    listOf("auto" to term(R.string.nx_7eb336e42cb5), "direct" to term(R.string.nx_b06325c5660f),
                        "proxy" to term(R.string.nx_5e84ea61e838))) { mode = it }
                OptionSwitch(term(R.string.subscription_connected_gate), term(R.string.subscription_connected_help), connected) { connected = it }
                OptionSwitch(term(R.string.subscription_dedup), term(R.string.subscription_dedup_help), dedup) { dedup = it }
                OutlinedTextField(interval, { interval = it }, label = { Text(term(R.string.subscription_interval)) }, singleLine = true)
                TextButton(onClick = { advanced = !advanced }) { Text(term(R.string.subscription_advanced_tls)) }
                if (advanced) {
                    OutlinedTextField(pin, { pin = it }, enabled = !untrusted, label = { Text(term(R.string.subscription_pin)) },
                        singleLine = true, supportingText = { Text(term(R.string.subscription_pin_description)) })
                    OptionSwitch(term(R.string.subscription_allow_untrusted), term(R.string.subscription_allow_untrusted_hint), untrusted) {
                        if (it) confirmUntrusted = true else untrusted = false
                    }
                }
            }
        }, confirmButton = {
            TextButton(enabled = name.isNotBlank() && url.isNotBlank() && interval.toLongOrNull()?.let { it in 0L..720L } == true,
                onClick = { confirm(name, url, agent, connected, interval.toLong(), if (untrusted) "" else pin, mode, dedup, untrusted) }) {
                    Text(term(if (initial == null) R.string.nx_7a8a11ead507 else R.string.nx_a3030bf8f16d))
                }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text(term(R.string.nx_2cd0f3be8738)) } })
    if (confirmUntrusted) AlertDialog(onDismissRequest = { confirmUntrusted = false },
        title = { Text(term(R.string.subscription_allow_untrusted)) },
        text = { Text(term(R.string.subscription_allow_untrusted_warning)) },
        confirmButton = { TextButton(onClick = { pin = ""; untrusted = true; confirmUntrusted = false }) {
            Text(term(R.string.subscription_allow_untrusted))
        } },
        dismissButton = { TextButton(onClick = { confirmUntrusted = false }) { Text(term(R.string.nx_2cd0f3be8738)) } })
}

@Composable
internal fun OptionSwitch(title: String, description: String, checked: Boolean, change: (Boolean) -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(description) },
        trailingContent = { Switch(checked = checked, onCheckedChange = change) })
}

@Composable
internal fun Choice(title: String, value: String, labels: List<Pair<String, String>>, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title)
        Box {
            OutlinedButton(onClick = { open = true }) { Text(labels.firstOrNull { it.first == value }?.second ?: value.ifEmpty { term(R.string.nx_1182c5454f11) }) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                labels.forEach { (key, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { change(key); open = false })
                }
            }
        }
    }
}

internal fun bytes(value: Long): String {
    if (value < 1024) return "$value B"
    val unit = (ln(value.toDouble()) / ln(1024.0)).toInt().coerceIn(1, 4)
    return String.format(Locale.getDefault(), "%.1f %s", value / 1024.0.pow(unit), listOf("B", "KB", "MB", "GB", "TB")[unit])
}
