package com.csqtt.client

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class QuickToggleTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()

        stateJob?.cancel()
        stateJob = scope.launch {
            try {
                TunnelManager.connectionState.collect { state ->
                    updateTile(state)
                }
            } catch (e: Exception) {
                Log.e("QuickToggleTile", "Error collecting running state", e)
            }
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        scope.launch {
            try {
                toggleTunnelFromQuickAction(this@QuickToggleTileService) { intent -> openActivity(intent) }
            } catch (e: Exception) {
                Log.e("QuickToggleTile", "Failed to toggle tunnel via QS tile", e)
                this@QuickToggleTileService.showRaisedToast("Ошибка запуска: ${e.localizedMessage}", Toast.LENGTH_SHORT)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun updateTile(connection: ConnectionState) {
        runCatching {
            qsTile?.apply {
                label = CsqttConstants.General.APP_NAME
                // the system tints a tile's icon: the one-colour C, a pause sign while paused (the operator, 2026-12-11:
                // a tile takes no colour of its own, its icon says the pause)
                icon = Icon.createWithResource(this@QuickToggleTileService, tileIconFor(connection))
                state = tileStateFor(connection)
                if (Build.VERSION.SDK_INT >= 29) {
                    subtitle = connection.label
                }
                updateTile()
            }
        }.onFailure { e ->
            Log.e("QuickToggleTile", "Failed to update QS tile state", e)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openActivity(intent: Intent) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    100,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.onFailure { e ->
            Log.e("QuickToggleTile", "Failed to open ${intent.component?.shortClassName}", e)
        }
    }
}

/** The tile's icon (P3 B6b-3): the C, or a pause sign while the run is paused, the Wi-Fi's or a server's work. */
internal fun tileIconFor(state: ConnectionState): Int = if (state.paused) R.drawable.ic_stat_pause else R.drawable.ic_stat_c

/** The tile follows the connection state (M-44): on while a run is on, unavailable while it stops. */
internal fun tileStateFor(state: ConnectionState): Int = when {
    state is ConnectionState.Stopping -> Tile.STATE_UNAVAILABLE
    state.powerIsOn -> Tile.STATE_ACTIVE
    else -> Tile.STATE_INACTIVE
}
