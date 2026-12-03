package info.nbox

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun VpnPanel(options: VpnOptions, native: Boolean, change: (VpnOptions) -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf<String?>(null) }
    var askLan by remember { mutableStateOf(false) }
    val readApps = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val input = requireNotNull(context.contentResolver.openInputStream(uri))
                    val data = input.use { stream ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            require(output.size() + count <= 256 * 1024)
                            output.write(buffer, 0, count)
                        }
                        output.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF")
                    }
                    appPackages(data).joinToString("\n")
                }
            }.onSuccess {
                change(options.copy(packages = it))
                message(term(R.string.nx_a85be7a9b47b))
            }.onFailure { message(term(R.string.nx_db63e0fc027f)) }
        }
    }
    val writeApps = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use {
                        it.write(appPackages(options.packages).joinToString("\n"))
                    }
                }
            }.onSuccess { message(term(R.string.nx_8abeefc181a9)) }.onFailure { message(term(R.string.nx_0c7ec13b6a17)) }
        }
    }
    if (native) Text(term(R.string.nx_c96dba540375))
    OutlinedButton(onClick = { edit = "port" }) { Text(term(R.string.local_port_value, options.localPort)) }
    OptionSwitch("IPv6", term(R.string.nx_078681080bea), options.ipv6) {
        change(options.copy(ipv6 = it, mtu = if (it && options.mtu in 1..1279) 0 else options.mtu))
    }
    Choice(term(R.string.nx_05ebd0093550), options.stack, listOf("" to term(R.string.nx_1bd0f8abe5c4), "system" to "System", "gvisor" to "gVisor", "mixed" to "Mixed")) {
        change(options.copy(stack = it))
    }
    OutlinedButton(onClick = { edit = "mtu" }) {
        Text("MTU：${if (options.mtu == 0) term(R.string.nx_1bd0f8abe5c4) else options.mtu.toString()}")
    }
    OptionSwitch(term(R.string.nx_9ddba5957c41), term(R.string.nx_eca8678f601d), options.lanSystemBypass) { change(options.copy(lanSystemBypass = it)) }
    OptionSwitch(term(R.string.nx_e3829ef6e860), term(R.string.nx_7e5cb7670217), options.lanCoreBypass) { change(options.copy(lanCoreBypass = it)) }
    OptionSwitch(term(R.string.nx_6424af044d40), term(R.string.nx_b2504e67fa1b), options.allowLan) {
        if (it) askLan = true else change(options.copy(allowLan = false))
    }
    OptionSwitch(term(R.string.nx_fcabecf48f72), term(R.string.nx_bf603e86b7af), options.systemProxy) { change(options.copy(systemProxy = it)) }
    OptionSwitch(term(R.string.nx_4727ff2a4431), term(R.string.nx_2e6bcade8f72), options.metered) { change(options.copy(metered = it)) }
    OptionSwitch(term(R.string.nx_0b6c3b8bbb38), term(R.string.nx_83f4e0056716), options.resolveDestination) { change(options.copy(resolveDestination = it)) }
    Choice(term(R.string.nx_3eb6074b6a2a), options.appMode, listOf("all" to term(R.string.nx_7a10e85ee8ce), "include" to term(R.string.nx_dde85e61f780), "exclude" to term(R.string.nx_df92cf2a03cd))) {
        change(options.copy(appMode = it))
    }
    if (options.appMode != "all") {
        Text(term(R.string.nx_ab895b85b21e, runCatching { appPackages(options.packages).size }.getOrDefault(0)))
        OutlinedButton(onClick = { edit = "apps" }) { Text(term(R.string.nx_46e5eb29c7d4)) }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = { edit = "packages" }) { Text(term(R.string.nx_dae6b63cc421)) }
            TextButton(onClick = { readApps.launch(arrayOf("text/plain", "application/octet-stream")) }) { Text(term(R.string.nx_105835b30cf3)) }
            TextButton(onClick = { writeApps.launch("nbox-apps.txt") }) { Text(term(R.string.nx_0ee70a944d4b)) }
        }
    }
    if (askLan) AlertDialog(onDismissRequest = { askLan = false }, title = { Text(term(R.string.nx_e9dbc7081dca)) },
        text = { Text(term(R.string.lan_port_warning, options.localPort)) },
        confirmButton = { TextButton(onClick = { askLan = false; change(options.copy(allowLan = true)) }) { Text(term(R.string.nx_8da97ddda990)) } },
        dismissButton = { TextButton(onClick = { askLan = false }) { Text(term(R.string.nx_2cd0f3be8738)) } })
    edit?.let { section ->
        if (section == "apps") {
            var choices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
            var selected by remember { mutableStateOf(appPackages(options.packages).toSet()) }
            var filter by remember { mutableStateOf("") }
            LaunchedEffect(Unit) {
                choices = withContext(Dispatchers.IO) {
                    val pm = context.packageManager
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                        .filter { it.first != context.packageName }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
                }
            }
            AlertDialog(onDismissRequest = { edit = null }, title = { Text(term(R.string.nx_46e5eb29c7d4)) }, text = {
                Column {
                    OutlinedTextField(filter, { filter = it }, label = { Text(term(R.string.nx_7dfd2ba45ff9)) }, singleLine = true)
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(choices.filter { it.first.contains(filter, true) || it.second.contains(filter, true) }, key = { it.first }) { (id, label) ->
                            ListItem(headlineContent = { Text(label) }, supportingContent = { Text(id) },
                                trailingContent = { Checkbox(id in selected, { checked -> selected = if (checked) selected + id else selected - id }) })
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = {
                change(options.copy(packages = selected.sorted().joinToString("\n"))); edit = null
            }) { Text(term(R.string.nx_a3030bf8f16d)) } }, dismissButton = { TextButton(onClick = { edit = null }) { Text(term(R.string.nx_2cd0f3be8738)) } })
        } else {
            val isMtu = section == "mtu"
            val isPort = section == "port"
            var text by remember(section) {
                mutableStateOf(if (isPort) options.localPort.toString() else if (isMtu) options.mtu.toString() else options.packages)
            }
            var invalid by remember(section) { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { edit = null }, title = { Text(if (isMtu) "MTU" else if (isPort) term(R.string.local_proxy_port) else term(R.string.nx_ad6016ea6b66)) },
                text = {
                    OutlinedTextField(text, { text = it; invalid = false }, isError = invalid, singleLine = isMtu || isPort,
                        label = { Text(if (isPort) term(R.string.local_proxy_port) else if (isMtu) term(R.string.nx_be133da190a7) else term(R.string.nx_2478d7a9538d)) })
                }, confirmButton = {
                    TextButton(onClick = {
                        runCatching {
                            if (isMtu) {
                                val mtu = text.trim().toInt()
                                require(mtu == 0 || mtu in (if (options.ipv6) 1280 else 576)..9000)
                                options.copy(mtu = mtu)
                            } else if (isPort) {
                                val port = text.trim().toInt()
                                require(port in 1024..65535)
                                options.copy(localPort = port)
                            } else options.copy(packages = appPackages(text).joinToString("\n"))
                        }.onSuccess { change(it); edit = null }.onFailure { invalid = true }
                    }) { Text(term(R.string.nx_a3030bf8f16d)) }
                }, dismissButton = { TextButton(onClick = { edit = null }) { Text(term(R.string.nx_2cd0f3be8738)) } })
        }
    }
}
