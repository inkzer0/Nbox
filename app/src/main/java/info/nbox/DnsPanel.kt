package info.nbox

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp

@Composable
internal fun DnsPanel(
    prefs: Settings, remote: (String) -> Unit, direct: (String) -> Unit, strategy: (String) -> Unit,
    directStrategy: (String) -> Unit, serverStrategy: (String) -> Unit, routeLink: (Boolean) -> Unit,
    fake: (Boolean) -> Unit, cache: (Boolean) -> Unit, changeRanges: (String, String) -> Unit,
) {
    var editing by remember { mutableStateOf<String?>(null) }
    val custom = "custom"
    Choice(term(R.string.nx_46fa4d789342), prefs.remoteDns.takeIf { value -> remoteDnsPresets.any { it.first == value } } ?: custom,
        remoteDnsPresets + (custom to term(R.string.nx_4eafa9e925b3))) { if (it == custom) editing = "remote" else remote(it) }
    if (remoteDnsPresets.none { it.first == prefs.remoteDns }) TextButton(onClick = { editing = "remote" }) { Text(term(R.string.nx_64ccd29b2b16)) }
    Choice(term(R.string.nx_7ead93af3273), prefs.directDns.takeIf { value -> directDnsPresets.any { it.first == value } } ?: custom,
        directDnsPresets + (custom to term(R.string.nx_4eafa9e925b3))) { if (it == custom) editing = "direct" else direct(it) }
    if (directDnsPresets.none { it.first == prefs.directDns }) TextButton(onClick = { editing = "direct" }) { Text(term(R.string.nx_8a279e443b2a)) }
    val strategies = listOf("" to term(R.string.nx_7eb336e42cb5), "prefer_ipv4" to term(R.string.nx_3d7d10b1c631),
        "prefer_ipv6" to term(R.string.nx_f0ef39242684), "ipv4_only" to term(R.string.nx_99184bf30c09),
        "ipv6_only" to term(R.string.nx_88dc1ecaf920))
    Choice(term(R.string.remote_dns_strategy), prefs.dnsStrategy, strategies, strategy)
    Choice(term(R.string.direct_dns_strategy), prefs.directDnsStrategy, strategies, directStrategy)
    Choice(term(R.string.server_dns_strategy), prefs.serverDnsStrategy, strategies, serverStrategy)
    OptionSwitch(term(R.string.dns_route_link), term(R.string.dns_route_description), prefs.dnsRouteLink, routeLink)
    OptionSwitch("Fake IP", term(R.string.nx_28080e7df39e), prefs.fakeIp, fake)
    if (prefs.fakeIp) {
        Text("IPv4：${prefs.fakeIp4}    IPv6：${prefs.fakeIp6}")
        OutlinedButton(onClick = { editing = "fake" }) { Text(term(R.string.nx_fe7acc49bd13)) }
    }
    OptionSwitch(term(R.string.nx_4cc848e66d97), term(R.string.nx_53211e0b840b), prefs.cache, cache)

    editing?.let { section ->
        if (section == "fake") {
            var v4 by remember { mutableStateOf(prefs.fakeIp4) }
            var v6 by remember { mutableStateOf(prefs.fakeIp6) }
            var error by remember { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { editing = null }, title = { Text(term(R.string.nx_cc68c3bb736b)) }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(v4, { v4 = it; error = false }, label = { Text("IPv4 CIDR") }, isError = error)
                    OutlinedTextField(v6, { v6 = it; error = false }, label = { Text("IPv6 CIDR") }, isError = error)
                    if (error) Text(term(R.string.nx_00062e11a8c0), color = MaterialTheme.colorScheme.error)
                }
            }, confirmButton = {
                TextButton(onClick = {
                    runCatching { checkFakePrefix(v4, false) to checkFakePrefix(v6, true) }.onSuccess {
                        changeRanges(it.first, it.second); editing = null
                    }.onFailure { error = true }
                }) { Text(term(R.string.nx_a3030bf8f16d)) }
            }, dismissButton = { TextButton(onClick = { editing = null }) { Text(term(R.string.nx_2cd0f3be8738)) } })
        } else {
            val isDirect = section == "direct"
            var address by remember(section) { mutableStateOf(if (isDirect) prefs.directDns else prefs.remoteDns) }
            var error by remember(section) { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { editing = null }, title = { Text(if (isDirect) term(R.string.nx_67bfdfcc5dad) else term(R.string.nx_137e95768e7a)) },
                text = {
                    OutlinedTextField(address, { address = it; error = false }, singleLine = true, isError = error,
                        label = { Text(term(R.string.nx_d3716cc5a2f5)) }, supportingText = { Text(if (error) term(R.string.nx_91f955ce5d7b) else term(R.string.nx_7aa8b7fe27c4)) })
                }, confirmButton = {
                    TextButton(enabled = address.isNotBlank(), onClick = {
                        runCatching { dnsServer(address, isDirect) }.onSuccess {
                            if (isDirect) direct(address.trim()) else remote(address.trim())
                            editing = null
                        }.onFailure { error = true }
                    }) { Text(term(R.string.nx_a3030bf8f16d)) }
                }, dismissButton = { TextButton(onClick = { editing = null }) { Text(term(R.string.nx_2cd0f3be8738)) } })
        }
    }
}
