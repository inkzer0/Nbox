package info.nbox

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun GroupEditDialog(group: NativeProfile, groups: List<NativeProfile>, close: () -> Unit,
    save: (NativeProfile) -> Unit) {
    var draft by remember(group) { mutableStateOf(group) }
    val hops = remember(groups, group.id) { chainChoices(groups, group) }
    val choices = listOf("" to term(R.string.nx_4e30d7c9ed2b)) + hops.map { it.ref.token() to it.label }
    AlertDialog(onDismissRequest = close, title = { Text(term(R.string.nx_b2617bf9ae66)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft.name, { draft = draft.copy(name = it) }, label = { Text(term(R.string.nx_d7e266bdc806)) }, singleLine = true)
            if (!group.full && group.chainLanding.isEmpty()) {
                OptionSwitch(term(R.string.use_selector), term(R.string.applies_on_connect), draft.useSelector) {
                    draft = draft.copy(useSelector = it)
                }
                Choice(term(R.string.nx_169452322e32), draft.frontHop, choices) { draft = draft.copy(frontHop = it) }
                Choice(term(R.string.nx_1e2d3a6ab645), draft.landingHop, choices) { draft = draft.copy(landingHop = it) }
                Text(term(R.string.nx_2a6c783faeaa))
            }
        }
    }, confirmButton = {
        TextButton(enabled = draft.name.trim().length in 1..128 &&
            (draft.frontHop.isBlank() || draft.frontHop != draft.landingHop),
            onClick = { save(draft.copy(name = draft.name.trim())) }) { Text(term(R.string.nx_a3030bf8f16d)) }
    }, dismissButton = { TextButton(onClick = close) { Text(term(R.string.nx_2cd0f3be8738)) } })
}


@Composable
internal fun StandaloneChainDialog(profile: NativeProfile, groups: List<NativeProfile>, result: (NativeProfile?) -> Unit) {
    val adding = profile.chainLanding.isEmpty()
    var name by remember(profile) { mutableStateOf(profile.name) }
    var front by remember(profile) { mutableStateOf(profile.frontHop) }
    var landing by remember(profile) { mutableStateOf(profile.chainLanding) }
    val choices = remember(groups, profile.id) { chainChoices(groups, profile).map { it.ref.token() to it.label } }
    AlertDialog(onDismissRequest = { result(null) }, title = { Text(term(R.string.add_chain_node)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text(term(R.string.nx_d7e266bdc806)) }, singleLine = true)
            Choice(term(R.string.nx_169452322e32), front, choices) { front = it }
            Choice(term(R.string.nx_1e2d3a6ab645), landing, choices) { landing = it }
        }
    }, confirmButton = {
        TextButton(enabled = name.trim().length in 1..128 && front != landing &&
            choices.any { it.first == front } && choices.any { it.first == landing }, onClick = {
            val tag = if (adding) name.trim() else profile.tags().single()
            val doc = org.json.JSONObject().put("outbounds", org.json.JSONArray().put(
                org.json.JSONObject().put("tag", tag).put("type", "selector").put("outbounds", org.json.JSONArray())))
            result(profile.copy(name = name.trim(), document = doc.toString(), frontHop = front, chainLanding = landing))
        }) { Text(term(R.string.nx_a3030bf8f16d)) }
    }, dismissButton = { TextButton(onClick = { result(null) }) { Text(term(R.string.nx_2cd0f3be8738)) } })
}
