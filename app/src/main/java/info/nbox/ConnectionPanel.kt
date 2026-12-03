package info.nbox

import android.content.Context
import android.net.Uri
import android.os.Bundle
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
import org.json.JSONArray

internal data class TrafficSummary(val all: Transfer = Transfer(), val direct: Transfer = Transfer(), val node: Transfer = Transfer())

private fun address(context: Context) = Uri.parse("content://${context.packageName}.tunnel")

internal fun readTraffic(context: Context, profile: String, tag: String): TrafficSummary {
    val b = context.contentResolver.call(address(context), "traffic-totals", null, Bundle().apply {
        putString("profile", profile)
        putString("tag", tag)
    }) ?: return TrafficSummary()
    return TrafficSummary(Transfer(b.getLong("totalUp"), b.getLong("totalDown")),
        Transfer(b.getLong("directUp"), b.getLong("directDown")), Transfer(b.getLong("nodeUp"), b.getLong("nodeDown")))
}

private fun readConnections(context: Context): List<ConnectionRow> {
    val raw = context.contentResolver.call(address(context), "connections", null, null)?.getString("rows") ?: "[]"
    val arr = JSONArray(raw)
    return (0 until arr.length()).map {
        val row = arr.getJSONObject(it)
        ConnectionRow(row.getString("id"), row.getString("destination"), row.getString("network"), row.getString("protocol"),
            row.getString("outbound"), row.getBoolean("direct"), Transfer(row.getLong("up"), row.getLong("down")),
            row.getLong("started"))
    }
}

@Composable
internal fun ConnectionPanel(close: () -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    var rows by remember { mutableStateOf<List<ConnectionRow>>(emptyList()) }
    var confirmAll by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun closeConnection(id: String?) {
        scope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.call(address(context), "close-connection", id, null)
                    ?.getBoolean("closed") == true }.getOrDefault(false)
            }
            if (!done) message(term(R.string.nx_c3934cb9b908))
        }
    }
    LaunchedEffect(context) {
        while (true) {
            rows = withContext(Dispatchers.IO) { runCatching { readConnections(context) }.getOrDefault(emptyList()) }
            delay(1500)
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text(term(R.string.nx_3726bcb6903f)) }, text = {
        Column {
            if (rows.isEmpty()) Text(term(R.string.nx_3696c244fdea))
            else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(rows, key = { it.id }) { row ->
                    ListItem(headlineContent = { Text(row.destination) },
                        supportingContent = {
                            Text("${row.network} · ${row.outbound}\n↑ ${bytes(row.totals.up)}  ↓ ${bytes(row.totals.down)}")
                        }, trailingContent = { TextButton(onClick = { closeConnection(row.id) }) { Text(term(R.string.nx_f33ac04eece6)) } })
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text(term(R.string.nx_c0b3fbff51cc)) } },
        dismissButton = { TextButton(enabled = rows.isNotEmpty(), onClick = { confirmAll = true }) { Text(term(R.string.nx_226d71849989)) } })
    if (confirmAll) AlertDialog(onDismissRequest = { confirmAll = false }, title = { Text(term(R.string.nx_baf43db22ab6)) },
        confirmButton = { TextButton(onClick = { confirmAll = false; closeConnection(null) }) { Text(term(R.string.nx_f33ac04eece6)) } },
        dismissButton = { TextButton(onClick = { confirmAll = false }) { Text(term(R.string.nx_2cd0f3be8738)) } })
}
