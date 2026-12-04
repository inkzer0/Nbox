package info.nbox

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Resume the last successful configuration only; never infer an unapproved default VPN at boot. */
internal fun startSavedConnection(context: Context, vpnOnly: Boolean = false): Boolean {
    val configuration = savedSuccessfulConfig(context, vpnOnly) ?: return false
    val mode = configMode(configuration.config)
    if (mode == "vpn" && VpnService.prepare(context) != null) return false
    context.startForegroundService(Intent(context, TunnelService::class.java)
        .setAction(TunnelService.ACTION_RESUME_SAVED).putExtra("mode", mode))
    return true
}

internal fun isSystemAlwaysOnVpnOnOlderAndroid(context: Context): Boolean =
    Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && runCatching {
        AndroidSettings.Secure.getString(context.contentResolver, "always_on_vpn_app") == context.packageName
    }.getOrDefault(false)

class BootConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // Android 10 and 11 bootstrap always-on with a temporary background exemption.
        // If it expires during startup, use the boot broadcast's foreground service exemption.
        if (isSystemAlwaysOnVpnOnOlderAndroid(context)) {
            runCatching {
                context.startForegroundService(Intent(context, TunnelService::class.java)
                    .setAction(TunnelService.ACTION_RESUME_ALWAYS_ON))
            }
            return
        }
        val result = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (context.settingsFlow.first().autoStart &&
                    TunnelService.state(context).phase in setOf("stopped", "error")) {
                    // A local proxy foreground service is not started from BOOT_COMPLETED.
                    startSavedConnection(context, vpnOnly = true)
                }
            } catch (_: Exception) {
                // A denied launch must not prompt for permissions from the background.
            } finally { result.finish() }
        }
    }
}

class NboxTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        val state = runCatching { TunnelService.state(this) }.getOrDefault(RunningState())
        if (state.phase == "stopping") return
        if (state.phase in setOf("starting", "running")) {
            runCatching { startService(Intent(this, TunnelService::class.java).setAction(TunnelService.ACTION_STOP)) }
        } else if (!runCatching { startSavedConnection(this) }.getOrDefault(false)) {
            val launch = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 11, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            } else {
                openLegacyTileActivity(launch)
            }
        }
        refreshTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openLegacyTileActivity(intent: Intent) {
        check(Build.VERSION.SDK_INT < 34)
        startActivityAndCollapse(intent)
    }

    private fun refreshTile() {
        val state = runCatching { TunnelService.state(this) }.getOrDefault(RunningState())
        qsTile?.apply {
            this.state = when (state.phase) {
                "starting", "stopping" -> Tile.STATE_UNAVAILABLE
                "running" -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            subtitle = when (state.phase) {
                "running" -> term(R.string.nx_5be0323e8adc); "starting" -> term(R.string.nx_694186911ae3); "stopping" -> term(R.string.nx_b8d23e667305); else -> term(R.string.nx_3d52574ce150)
            }
            updateTile()
        }
    }
}

internal fun publishNboxShortcuts(context: Context) {
    val targets = listOf(
        Triple("connect", "info.nbox.shortcut.CONNECT", R.string.shortcut_connect),
        Triple("disconnect", "info.nbox.shortcut.DISCONNECT", R.string.shortcut_disconnect),
    )
    val shortcuts = targets.map { (id, action, label) ->
        ShortcutInfo.Builder(context, id).setShortLabel(context.getString(label))
            .setIcon(Icon.createWithResource(context, R.mipmap.ic_nbox))
            .setIntent(Intent(context, NboxShortcutActivity::class.java).setAction(action)).build()
    }
    runCatching { context.getSystemService(ShortcutManager::class.java).dynamicShortcuts = shortcuts }
}

class NboxShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val command = intent.action
        if (command == "info.nbox.shortcut.DISCONNECT") {
            val s = runCatching { TunnelService.state(this) }.getOrDefault(RunningState())
            if (s.phase in setOf("starting", "running")) runCatching {
                startService(Intent(this, TunnelService::class.java).setAction(TunnelService.ACTION_STOP))
            }
        } else if (command == "info.nbox.shortcut.CONNECT") {
            val s = runCatching { TunnelService.state(this) }.getOrDefault(RunningState())
            if (s.phase in setOf("stopped", "error") && !runCatching { startSavedConnection(this) }.getOrDefault(false)) {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        }
        finish()
    }
}
