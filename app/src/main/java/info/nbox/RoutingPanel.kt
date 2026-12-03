package info.nbox

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private val presets get() = listOf("google-cn" to term(R.string.nx_7006f03f1f9b),
    "cn-domain" to term(R.string.nx_d27df34bfee4), "cn-ip" to term(R.string.nx_2abefb096502),
    "ir-domain" to term(R.string.nx_a61a443a4d5a), "ir-ip" to term(R.string.nx_50d79fd49e19),
    "ru-domain" to term(R.string.nx_4a2287f4bc74), "ru-ip" to term(R.string.nx_56e74110fa6d))

@Composable
internal fun RoutingPanel(
    settings: Settings, completeProfile: Boolean, nodes: List<Pair<String, String>>,
    quic: (Boolean) -> Unit, ads: (Boolean) -> Unit, presetChange: (Set<String>) -> Unit,
    sniff: (Boolean) -> Unit, defaultRoute: (String, String) -> Unit,
    message: (String) -> Unit,
) {
    val context = LocalContext.current
    val dao = remember(context) { ProfilesDatabase.get(context).routing() }
    val rules by remember(dao) { dao.ruleFlow() }.collectAsState(initial = emptyList())
    val sets by remember(dao) { dao.setFlow() }.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var editRule by remember { mutableStateOf<RouteRule?>(null) }
    var editSet by remember { mutableStateOf<ManagedRuleSet?>(null) }
    var deletingRule by remember { mutableStateOf<RouteRule?>(null) }
    var deletingSet by remember { mutableStateOf<ManagedRuleSet?>(null) }
    fun change(block: suspend () -> Unit) { scope.launch {
        try { withContext(Dispatchers.IO) { block() } }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { message(term(R.string.nx_bd1ec755ccc4)) }
    } }

    Text(term(R.string.nx_dc66e11ac850), style = MaterialTheme.typography.titleLarge)
    Text(if (completeProfile) term(R.string.nx_fa13bd7da3c7)
        else term(R.string.nx_84523f171af0))
    OptionSwitch(term(R.string.nx_06ec3be16a2f), term(R.string.nx_c1db1cdec5ec), settings.blockQuic, quic)
    OptionSwitch(term(R.string.nx_47ed592ac64e), term(R.string.nx_c74b6a66e90e), settings.blockAds, ads)
    OptionSwitch(term(R.string.standard_sniff), term(R.string.standard_sniff_help), settings.sniff, sniff)
    Choice(term(R.string.unmatched_traffic), settings.defaultRoute, routeActions.filter { it.first != "node" || nodes.isNotEmpty() }) {
        defaultRoute(it, if (it == "node") settings.defaultNode.takeIf { n -> nodes.any { entry -> entry.first == n } } ?: nodes.firstOrNull()?.first.orEmpty() else "")
    }
    if (settings.defaultRoute == "node") {
        Choice(term(R.string.unmatched_node), settings.defaultNode, nodes) { defaultRoute("node", it) }
    }
    for ((key, name) in presets) {
        if ((key.startsWith("ir-") || key.startsWith("ru-")) && java.util.Locale.getDefault().country == "CN" &&
            key !in settings.presets) continue
        OptionSwitch(name, if (key == "google-cn") "googleapis.cn" else term(R.string.nx_1e97a3638013), key in settings.presets) {
            presetChange(if (it) settings.presets + key else settings.presets - key)
        }
    }
    HorizontalDivider()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { editRule = RouteRule(name = "", match = "domain_suffix", expression = "", action = "proxy") }) {
            Text(term(R.string.nx_83009fcfe6c1))
        }
        OutlinedButton(onClick = { editSet = ManagedRuleSet(name = "", label = "", type = "remote", source = "", format = "binary") }) {
            Text(term(R.string.nx_f859671f130f))
        }
    }
    Text(term(R.string.nx_51c22886b573), style = MaterialTheme.typography.titleLarge)
    if (rules.isEmpty()) Text(term(R.string.nx_353bf63b4a9b))
    rules.forEachIndexed { index, rule ->
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp)) {
                OptionSwitch(rule.name,
                    (routeMatches.firstOrNull { it.first == rule.match }?.second ?: rule.match) + " · " +
                        (routeActions.firstOrNull { it.first == rule.action }?.second ?: rule.action), rule.enabled) {
                    change {
                        val candidate = rule.copy(enabled = it)
                        if (it) checkRoutingRuleForSave(candidate, dao.sets().associateBy { it.id })
                        dao.put(candidate)
                    }
                }
                Row {
                    TextButton(onClick = { editRule = rule }) { Text(term(R.string.nx_051836569928)) }
                    TextButton(enabled = index > 0, onClick = { change { dao.swap(rule, rules[index - 1]) } }) { Text(term(R.string.nx_f853a70b1204)) }
                    TextButton(enabled = index < rules.lastIndex, onClick = { change { dao.swap(rule, rules[index + 1]) } }) { Text(term(R.string.nx_e75e8b4e5c97)) }
                    TextButton(onClick = { deletingRule = rule }) { Text(term(R.string.nx_2f9daa828907)) }
                }
            }
        }
    }
    Text(term(R.string.nx_dd373f784880), style = MaterialTheme.typography.titleLarge)
    if (sets.isEmpty()) Text(term(R.string.nx_38f14b3a149a))
    sets.forEach { set ->
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp)) {
                OptionSwitch(set.name, if (set.type == "remote") term(R.string.nx_8d6dbf1650b2, set.interval) else term(R.string.nx_bf4ad761840f),
                    set.enabled) { change { dao.put(set.copy(enabled = it)) } }
                Row {
                    TextButton(onClick = { editSet = set }) { Text(term(R.string.nx_051836569928)) }
                    TextButton(onClick = { deletingSet = set }) { Text(term(R.string.nx_2f9daa828907)) }
                }
            }
        }
    }
    editRule?.let { initial ->
        RuleDialog(initial, sets, nodes, { editRule = null }) { value ->
            change {
                checkRoutingRuleForSave(value, dao.sets().associateBy { it.id })
                dao.put(value)
                withContext(Dispatchers.Main) { editRule = null }
            }
        }
    }
    editSet?.let { initial ->
        RuleSetDialog(initial, { editSet = null }) { value, file ->
            change {
                require(dao.sets().none { it.id != value.id && it.label == value.label }) { "Duplicate rule-set label" }
                val new = if (file != null) value.copy(source = copyRuleAsset(context, file, value.format)) else value
                try {
                    encodeRuleSet(new)
                    if (new.type == "local") {
                        val preview = generateBuiltInConfig(Settings(mode = "proxy"),
                            RoutingState(sets = listOf(new.copy(enabled = true)))) { error("No preset") }
                        io.nekohasekai.libbox.Libbox.checkConfig(preview)
                    }
                } catch (error: Exception) {
                    if (file != null) File(new.source).delete()
                    throw error
                }
                dao.put(new)
                withContext(Dispatchers.Main) { editSet = null }
            }
        }
    }
    deletingRule?.let { item ->
        ConfirmRemove(term(R.string.nx_e7952a06eaff), term(R.string.nx_077057e0de7d, item.name), { deletingRule = null }) {
            deletingRule = null
            change { dao.remove(item) }
        }
    }
    deletingSet?.let { item ->
        ConfirmRemove(term(R.string.nx_744b0241854c), term(R.string.nx_1b9c93371f95, item.name), { deletingSet = null }) {
            deletingSet = null
            change { dao.removeUnreferenced(item) }
        }
    }
}

@Composable
private fun RuleDialog(initial: RouteRule, sets: List<ManagedRuleSet>, nodes: List<Pair<String, String>>, close: () -> Unit, save: (RouteRule) -> Unit) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var conditions by remember(initial) { mutableStateOf(initial.conditions()) }
    fun replace(index: Int, value: MatchCondition) {
        conditions = conditions.toMutableList().apply { this[index] = value }
    }
    AlertDialog(onDismissRequest = close, title = { Text(term(R.string.nx_9448d316eab8)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft.name, { draft = draft.copy(name = it) }, label = { Text(term(R.string.nx_d44e9b3d3b31)) }, singleLine = true)
            for ((index, condition) in conditions.withIndex()) {
                if (index > 0) HorizontalDivider()
                Choice(term(R.string.nx_6fea09537391, index + 1), condition.match, routeMatches) {
                    replace(index, MatchCondition(it, ""))
                }
                if (condition.match == "rule_set") {
                    Choice(term(R.string.nx_dd373f784880), condition.expression, sets.filter { it.enabled }.map { it.id to it.name }) {
                        replace(index, condition.copy(expression = it))
                    }
                } else {
                    OutlinedTextField(condition.expression, { replace(index, condition.copy(expression = it)) },
                        label = { Text(term(R.string.nx_f56dd05e1d51)) }, supportingText = { Text(term(R.string.nx_c7713e26d51a)) })
                }
                if (conditions.size > 1) TextButton(onClick = { conditions = conditions.filterIndexed { i, _ -> i != index } }) {
                    Text(term(R.string.nx_d40a4310bde4))
                }
            }
            OutlinedButton(enabled = conditions.size < 16, onClick = {
                conditions = conditions + MatchCondition("domain_suffix", "")
            }) { Text(term(R.string.nx_0e3c221bb349)) }
            if (conditions.size > 1) Text(term(R.string.nx_c4fde53aafaa))
            Choice(term(R.string.nx_d30248f2c2ae), draft.action, routeActions.filter { it.first != "node" || nodes.isNotEmpty() }) { draft = draft.copy(action = it, outbound = "") }
            if (draft.action == "node") Choice(term(R.string.nx_0b8fec14949d), draft.outbound, nodes) {
                draft = draft.copy(outbound = it)
            }
        }
    }, confirmButton = {
        TextButton(enabled = draft.name.isNotBlank() && conditions.all { it.expression.isNotBlank() } &&
            (draft.action != "node" || draft.outbound.isNotBlank()), onClick = {
            val trimmed = conditions.map { it.copy(expression = it.expression.trim()) }
            save(draft.copy(name = draft.name.trim()).withConditions(trimmed))
        }) { Text(term(R.string.nx_a3030bf8f16d)) }
    }, dismissButton = { TextButton(onClick = close) { Text(term(R.string.nx_2cd0f3be8738)) } })
}

@Composable
private fun RuleSetDialog(initial: ManagedRuleSet, close: () -> Unit, save: (ManagedRuleSet, Uri?) -> Unit) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var interval by remember(initial) { mutableStateOf(initial.interval.toString()) }
    var file by remember(initial) { mutableStateOf<Uri?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) file = it }
    AlertDialog(onDismissRequest = close, title = { Text(term(R.string.nx_dd373f784880)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft.name, { draft = draft.copy(name = it) }, label = { Text(term(R.string.nx_d44e9b3d3b31)) }, singleLine = true)
            OutlinedTextField(draft.label, { draft = draft.copy(label = it) }, label = { Text(term(R.string.nx_1d0fd5f9336d)) }, singleLine = true)
            Choice(term(R.string.nx_a488e93d69cc), draft.type, listOf("remote" to term(R.string.nx_63340f3743ee), "local" to term(R.string.nx_57e88a43ef2b))) {
                if (it != draft.type) { file = null; draft = draft.copy(type = it, source = "") }
            }
            Choice(term(R.string.nx_0e8b1c78c5f3), draft.format, listOf("binary" to "SRS", "source" to "JSON")) {
                if (it != draft.format) { file = null; draft = draft.copy(format = it, source = if (draft.type == "local") "" else draft.source) }
            }
            if (draft.type == "remote") {
                OutlinedTextField(draft.source, { draft = draft.copy(source = it) }, label = { Text("URL") }, singleLine = true)
                OutlinedTextField(interval, { interval = it }, label = { Text(term(R.string.nx_c904c09cea96)) }, singleLine = true)
            } else {
                OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }) {
                    Text(if (file != null) term(R.string.nx_4848eddc988d) else if (draft.source.isNotEmpty()) term(R.string.nx_0ff772170aca) else term(R.string.nx_822fb37dba29))
                }
            }
        }
    }, confirmButton = {
        val validInterval = draft.type == "local" || interval.toLongOrNull()?.let { it in 1..720 } == true
        TextButton(enabled = draft.name.isNotBlank() && draft.label.isNotBlank() && (draft.source.isNotBlank() || file != null) && validInterval,
            onClick = { save(draft.copy(name = draft.name.trim(), label = draft.label.trim(), source = draft.source.trim(),
                interval = interval.toLongOrNull() ?: draft.interval), file) }) { Text(term(R.string.nx_a3030bf8f16d)) }
    }, dismissButton = { TextButton(onClick = close) { Text(term(R.string.nx_2cd0f3be8738)) } })
}

@Composable
private fun ConfirmRemove(title: String, body: String, close: () -> Unit, remove: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = { Text(body) },
        confirmButton = { TextButton(onClick = remove) { Text(term(R.string.nx_2f9daa828907)) } },
        dismissButton = { TextButton(onClick = close) { Text(term(R.string.nx_2cd0f3be8738)) } })
}

private fun copyRuleAsset(context: Context, uri: Uri, format: String): String {
    val dir = File(context.filesDir, "user-rules").apply { check(isDirectory || mkdirs()) }
    val filename = UUID.randomUUID().toString() + if (format == "binary") ".srs" else ".json"
    val dst = AtomicFile(File(dir, filename))
    val output = dst.startWrite()
    try {
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= 32L * 1024 * 1024)
                output.write(buffer, 0, count)
            }
            require(total > 0)
        }
        dst.finishWrite(output)
    } catch (e: Exception) { dst.failWrite(output); throw e }
    return dst.baseFile.path
}
