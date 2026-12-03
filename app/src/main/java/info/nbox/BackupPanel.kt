package info.nbox

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BackupPanel(isConnected: Boolean, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var exportPrompt by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf<Uri?>(null) }
    fun work(success: String, failure: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { block() }; message(success) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { message(failure) }
            finally { busy = false }
        }
    }
    val read = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) restore = it }
    val write = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) work(term(R.string.nx_988782aea86a), term(R.string.nx_59cb24a88730)) { writeBackup(context, uri) }
    }
    Text(term(R.string.nx_01cb92003092), style = MaterialTheme.typography.titleLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !busy, onClick = { exportPrompt = true }) { Text(term(R.string.nx_e9d3dd690a4e)) }
        OutlinedButton(enabled = !busy && !isConnected, onClick = { read.launch(arrayOf("application/zip", "application/octet-stream")) }) {
            Text(term(R.string.nx_1ae486278078))
        }
    }
    if (isConnected) Text(term(R.string.nx_de116a7829e6))
    if (exportPrompt) AlertDialog(onDismissRequest = { exportPrompt = false },
        title = { Text(term(R.string.nx_d4e0f4e9a201)) },
        text = { Text(term(R.string.nx_552be9577108)) },
        confirmButton = { TextButton(onClick = { exportPrompt = false; write.launch("nbox-${BuildConfig.VERSION_NAME}-backup.zip") }) { Text(term(R.string.nx_edfa33a3f470)) } },
        dismissButton = { TextButton(onClick = { exportPrompt = false }) { Text(term(R.string.nx_2cd0f3be8738)) } })
    restore?.let { target ->
        AlertDialog(onDismissRequest = { restore = null }, title = { Text(term(R.string.nx_563431c80d33)) },
            text = { Text(term(R.string.nx_b9ca03fece02)) },
            confirmButton = { TextButton(enabled = !isConnected, onClick = {
                restore = null
                work(term(R.string.nx_94a11f993040), term(R.string.nx_1fafe227d9bc)) { restoreBackup(context, target) }
            }) { Text(term(R.string.nx_e0534b8a4e46)) } },
            dismissButton = { TextButton(onClick = { restore = null }) { Text(term(R.string.nx_2cd0f3be8738)) } })
    }
}
