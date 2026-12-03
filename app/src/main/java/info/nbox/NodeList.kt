package info.nbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun NodeList(profile: NativeProfile, tags: List<String>, selected: String, delays: Map<String, Int?>,
    showServer: Boolean, choose: (String) -> Unit) {
    val descriptors = remember(profile.document) { nodeDescriptors(profile) }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
        items(tags, key = { it }) { tag ->
            val (protocol, address) = descriptors[tag] ?: ("" to "")
            ListItem(headlineContent = { Text(tag) }, supportingContent = {
                Text(if (showServer && address.isNotBlank()) "$protocol · $address" else protocol)
            }, leadingContent = {
                RadioButton(selected = tag == selected, onClick = null)
            }, trailingContent = {
                if (tag in delays) Text(delays[tag]?.let { "$it ms" } ?: term(R.string.nx_8fec97c85043))
            }, modifier = Modifier.clickable { choose(tag) })
            HorizontalDivider()
        }
    }
}

internal fun nodeDescriptors(profile: NativeProfile): Map<String, Pair<String, String>> {
        val config = org.json.JSONObject(profile.document)
        return buildMap<String, Pair<String, String>> {
            for (key in listOf("outbounds", "endpoints")) {
                val items = config.optJSONArray(key) ?: continue
                for (index in 0 until items.length()) {
                    val raw = items.getJSONObject(index)
                    val host = raw.optString("server")
                    val port = raw.optInt("server_port")
                    put(raw.getString("tag"), raw.optString("type") to
                        if (host.isNotBlank() && port in 1..65535) "$host:$port" else host)
                }
            }
        }
    }
