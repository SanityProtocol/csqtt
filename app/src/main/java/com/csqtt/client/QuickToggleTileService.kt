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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The curtain's tile. What Android asks of it, a tap and the way it went, and a failure are said in «Логи» under
 * «[ПЛИТКА]» (card p3-samsung-tile): a tile Android never asks, or a tap that never reaches the app, leaves no line there.
 */
class QuickToggleTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateJob: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        tileLog("tile_added", "Добавлена в шторку")
    }

    override fun onTileRemoved() {
        tileLog("tile_removed", "Убрана из шторки")
        super.onTileRemoved()
    }

    override fun onStartListening() {
        super.onStartListening()

        stateJob?.cancel()
        stateJob = scope.launch {
            try {
                combine(TunnelManager.connectionState, TunnelManager.waitSaid) { state, reason -> state to ProxyWait.of(state, reason) }
                    .distinctUntilChanged().collect { (state, wait) -> updateTile(state, wait) }
            } catch (e: CancellationException) {
                throw e // the curtain stopped listening: no failure
            } catch (e: Exception) {
                Log.e("QuickToggleTile", "Error collecting running state", e)
                tileLog("tile_listen_error", "Состояние не прочитано: ${e.javaClass.simpleName}: ${e.message.orEmpty()}", error = true)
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
                toggleTunnelFromQuickAction(this@QuickToggleTileService, said = { tileLog("tile_tap", "Нажатие: $it") }) { intent ->
                    openActivity(intent)
                }
            } catch (e: CancellationException) {
                throw e // the service is going: no failure of the tap
            } catch (e: Exception) {
                Log.e("QuickToggleTile", "Failed to toggle tunnel via QS tile", e)
                tileLog("tile_error", "Нажатие не выполнено: ${e.javaClass.simpleName}: ${e.message.orEmpty()}", error = true)
                this@QuickToggleTileService.showRaisedToast("Ошибка запуска: ${e.localizedMessage}", Toast.LENGTH_SHORT)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun updateTile(connection: ConnectionState, wait: ProxyWait?) {
        val word = wait?.short ?: connection.label
        runCatching {
            val tile = qsTile
            if (tile == null) {
                tileLog("tile_missing", "Не обновлена: Android не передал плитку")
                return
            }
            tile.apply {
                label = if (TunnelManager.proxyShown.value) getString(R.string.proxy_app_name) else CsqttConstants.General.APP_NAME
                // the system tints a tile's icon: the one-colour C, a pause sign while paused (the operator, 2026-12-11:
                // a tile takes no colour of its own, its icon says the pause)
                icon = Icon.createWithResource(this@QuickToggleTileService, tileIconFor(connection))
                state = tileStateFor(connection)
                if (Build.VERSION.SDK_INT >= 29) {
                    subtitle = word
                }
                updateTile()
            }
            tileLog("tile_state", "Показана: ${tileWord(tileStateFor(connection))} · $word")
        }.onFailure { e ->
            Log.e("QuickToggleTile", "Failed to update QS tile state", e)
            tileLog("tile_update_error", "Не обновлена: ${e.javaClass.simpleName}: ${e.message.orEmpty()}", error = true)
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
            tileLog("tile_open_error", "Не открылось ${intent.component?.shortClassName}: ${e.javaClass.simpleName}: ${e.message.orEmpty()}", error = true)
        }
    }
}

/** A line of the tile's in «Логи» (card p3-samsung-tile); an error one counts on «Логи»'s badge and is kept across a kill. */
private fun tileLog(key: String, text: String, error: Boolean = false) =
    TunnelManager.updateLog(key, "[ПЛИТКА] $text", if (error) 99 else 30, error, if (error) null else LogLevel.LOG)

/** The tile's state in the log's words: what the curtain was given to show. */
internal fun tileWord(state: Int): String = when (state) {
    Tile.STATE_ACTIVE -> "включена"
    Tile.STATE_INACTIVE -> "выключена"
    else -> "недоступна"
}

/** The tile's icon (P3 B6b-3): the C, or a pause sign while the run is paused, the Wi-Fi's or a server's work. */
internal fun tileIconFor(state: ConnectionState): Int = if (state.paused) R.drawable.ic_stat_pause else R.drawable.ic_stat_c

/** The tile follows the connection state (M-44): on while a run is on, unavailable while it stops. */
internal fun tileStateFor(state: ConnectionState): Int = when {
    state is ConnectionState.Stopping -> Tile.STATE_UNAVAILABLE
    state.powerIsOn -> Tile.STATE_ACTIVE
    else -> Tile.STATE_INACTIVE
}
