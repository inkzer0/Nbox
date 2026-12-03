package info.nbox

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.*
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.launch
import java.security.SecureRandom

internal fun isValidClashSecret(value: String): Boolean =
    value.length in 16..128 && value.all { it in '!'..'~' }

@Composable
internal fun ClashPanel(options: Settings, native: Boolean, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf(false) }
    var port by remember(options.clashPort) { mutableStateOf(options.clashPort.toString()) }
    var secret by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    fun makeSecret() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    Text("Clash API", style = MaterialTheme.typography.titleMedium)
    OptionSwitch(term(R.string.nx_a97b4050cb60), term(R.string.nx_64ef4028cb09, options.clashPort), options.clashApi) { enabled ->
        scope.launch {
            context.settings.edit {
                if (enabled && it[clashTokenKey].isNullOrBlank()) it[clashTokenKey] = makeSecret()
                it[clashEnabledKey] = enabled
            }
            message(if (native) term(R.string.nx_7c6d08b0e803) else term(R.string.nx_ef7ce073856b))
        }
    }
    if (options.clashApi) OutlinedButton(onClick = { edit = true }) { Text(term(R.string.clash_access_settings)) }
    if (edit) {
        val acceptedPort = port.toIntOrNull()?.takeIf { it in 1..65535 && it != options.vpnOptions.localPort }
        AlertDialog(onDismissRequest = { edit = false; secret = "" },
            title = { Text(term(R.string.clash_access_settings)) },
            text = { Column {
                OutlinedTextField(port, { port = it }, singleLine = true, label = { Text(term(R.string.clash_port)) })
                OutlinedTextField(secret, { secret = it }, singleLine = true,
                    label = { Text(term(R.string.clash_new_secret)) }, visualTransformation = PasswordVisualTransformation())
                Text(term(R.string.applies_on_connect))
            } },
            confirmButton = { TextButton(enabled = acceptedPort != null && (secret.isEmpty() || isValidClashSecret(secret)), onClick = {
                val replacement = secret
                secret = ""; edit = false
                scope.launch { context.settings.edit {
                    it[clashPortKey] = requireNotNull(acceptedPort)
                    if (replacement.isNotEmpty()) it[clashTokenKey] = replacement
                } }
            }) { Text(term(R.string.nx_a3030bf8f16d)) } },
            dismissButton = { TextButton(onClick = { edit = false; secret = "" }) { Text(term(R.string.nx_2cd0f3be8738)) } })
    }
    if (options.clashApi) OutlinedButton(onClick = { show = true }) { Text(term(R.string.nx_82479cb6ca73)) }
    if (show) AlertDialog(onDismissRequest = { show = false }, title = { Text(term(R.string.nx_f2f436bbe7db)) },
        text = { Text(term(R.string.nx_d845a5990c68, options.clashPort)) },
        confirmButton = { TextButton(enabled = options.clashSecret.isNotBlank(), onClick = {
            val clip = ClipData.newPlainText("Nbox API", options.clashSecret)
            clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            show = false
            message(term(R.string.nx_acabe4e534b7))
        }) { Text(term(R.string.nx_856566e0e69d)) } },
        dismissButton = { TextButton(onClick = { show = false }) { Text(term(R.string.nx_3fd47edce45b)) } })
}
