package info.nbox

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class ReleaseNotice(val newest: String, val available: Boolean, val page: String)

private fun compareVersion(first: String, second: String): Int {
    fun parts(value: String): List<Int> {
        val bare = value.removePrefix("v")
        require(bare.matches(Regex("[0-9]+(\\.[0-9]+){0,4}")))
        return bare.split('.').map(String::toInt)
    }
    val a = parts(first)
    val b = parts(second)
    for (i in 0 until maxOf(a.size, b.size)) {
        val cmp = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
        if (cmp != 0) return cmp
    }
    return 0
}

internal fun checkStableRelease(): ReleaseNotice {
    val link = "https://api.github.com/repos/inkzer0/Nbox/releases/latest"
    val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    val info = client.newCall(Request.Builder().url(link).header("Accept", "application/vnd.github+json")
        .header("User-Agent", "Nbox/${BuildConfig.VERSION_NAME}").build()).execute().use { response ->
        check(response.isSuccessful)
        val body = requireNotNull(response.body)
        val source = body.source()
        val bytes = okio.Buffer()
        while (true) {
            val count = source.read(bytes, 8192L)
            if (count < 0) break
            check(bytes.size <= 1024L * 1024)
        }
        JSONObject(bytes.readUtf8())
    }
    check(!info.optBoolean("prerelease") && !info.optBoolean("draft"))
    val tag = info.getString("tag_name")
    val compare = compareVersion(tag, BuildConfig.VERSION_NAME)
    return ReleaseNotice(tag, compare > 0, "https://github.com/inkzer0/Nbox/releases/tag/$tag")
}

internal data class DiagnosticEvent(val time: Long, val level: Int, val topic: String)

internal class SafeDiagnosticLog {
    private val lines = ArrayDeque<DiagnosticEvent>()

    @Synchronized fun record(level: Int, source: String) {
        val message = source.substringAfter("] ", source).trimStart()
        // Never expose upstream unstructured messages, connection labels, URLs, tags, tokens,
        // addresses, or authorization material. Keep timestamp, severity and component only.
        val topic = when {
            message.startsWith("dns", true) -> "DNS"
            message.startsWith("router", true) || message.startsWith("route", true) -> term(R.string.nx_b9670c85a4ab)
            message.startsWith("inbound", true) -> term(R.string.nx_3a47fe70da82)
            message.startsWith("outbound", true) -> term(R.string.nx_d30248f2c2ae)
            message.startsWith("network", true) -> term(R.string.nx_97b31b5d63f5)
            message.startsWith("service", true) -> term(R.string.nx_ec309ab207ef)
            else -> term(R.string.nx_416baf7ad2a7)
        }
        if (lines.size >= 160) lines.removeFirst()
        lines.addLast(DiagnosticEvent(System.currentTimeMillis(), level, topic))
    }

    @Synchronized fun clear() { lines.clear() }
    @Synchronized fun contents(): String = JSONArray(lines.map {
        JSONObject().put("time", it.time).put("level", it.level).put("topic", it.topic)
    }).toString()
}

private fun events(context: Context): List<DiagnosticEvent> {
    val uri = Uri.parse("content://${context.packageName}.tunnel")
    val data = context.contentResolver.call(uri, "diagnostic-logs", null, null)?.getString("entries") ?: "[]"
    val rows = JSONArray(data)
    return (0 until rows.length()).map { i ->
        rows.getJSONObject(i).let { DiagnosticEvent(it.getLong("time"), it.getInt("level"), it.getString("topic")) }
    }
}

internal val coreLogLevels = listOf("trace", "debug", "info", "warn", "error")

@Composable
internal fun AppToolsPanel(level: String, changeLevel: (String) -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<ReleaseNotice?>(null) }
    var checking by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf<List<DiagnosticEvent>>(emptyList()) }

    OutlinedButton(enabled = !checking, onClick = {
        checking = true
        scope.launch {
            try { release = withContext(Dispatchers.IO) { checkStableRelease() } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { message(term(R.string.nx_02bd25d05059)) }
            finally { checking = false }
        }
    }) { Text(term(R.string.nx_6da76bcd7e36)) }
    OutlinedButton(onClick = { showLogs = true }) { Text(term(R.string.nx_d6bf77cb1984)) }

    if (showLogs) {
        LaunchedEffect(context) {
            while (true) {
                log = withContext(Dispatchers.IO) { runCatching { events(context) }.getOrDefault(emptyList()) }
                delay(1800)
            }
        }
        AlertDialog(onDismissRequest = { showLogs = false }, title = { Text(term(R.string.nx_d6bf77cb1984)) }, text = {
            Column {
                Text(term(R.string.nx_7db9714a9c86))
                Choice(term(R.string.core_log_level), level, coreLogLevels.map { it to it.replaceFirstChar(Char::uppercase) }, changeLevel)
                Text(term(R.string.applies_on_connect))
                LazyColumn(Modifier.heightIn(max = 350.dp)) {
                    items(log.asReversed()) { entry ->
                        val time = java.text.DateFormat.getTimeInstance().format(java.util.Date(entry.time))
                        val level = when (entry.level) { 0 -> "PANIC"; 1 -> "FATAL"; 2 -> "ERROR"; 3 -> "WARN"
                            4 -> "INFO"; 5 -> "DEBUG"; else -> "TRACE" }
                        ListItem(headlineContent = { Text("$time · $level · ${entry.topic}") })
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { showLogs = false }) { Text(term(R.string.nx_3fd47edce45b)) } },
            dismissButton = { TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        val uri = Uri.parse("content://${context.packageName}.tunnel")
                        context.contentResolver.call(uri, "diagnostic-logs-clear", null, null)
                    }
                    log = emptyList()
                }
            }) { Text(term(R.string.nx_1ef3de06b32e)) } })
    }
    release?.let { item ->
        AlertDialog(onDismissRequest = { release = null }, title = { Text(term(R.string.nx_1cf537afacce)) },
            text = { Text(if (item.available) term(R.string.nx_348c53800d8e, item.newest) else term(R.string.nx_3a97af776acb, item.newest)) },
            confirmButton = { TextButton(onClick = {
                release = null
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.page))) }
                    .onFailure { message(term(R.string.nx_d8882cacbfd8)) }
            }) { Text(term(R.string.nx_7eb97e5b947e)) } },
            dismissButton = { TextButton(onClick = { release = null }) { Text(term(R.string.nx_3fd47edce45b)) } })
    }
}
