package com.csqtt.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The first thing the new version does, whoever installed it: the run the update ended begins again — with no switch, as the user
 * never turned the VPN off —, the downloaded file goes, and the user is told, since Android lets no app open itself again. Android's
 * answers about an install come here too ([UpdateRun]).
 */
class AfterUpdate : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_ANSWER) return UpdateRun.answered(context, intent)
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        TunnelManager.scope.launch {
            try {
                val store = SettingsStore(app)
                runCatching {
                    if (AfterRestart.cause(app, store, store.lastStopCause.first().ifBlank { null }) == StopCause.UPDATED) {
                        AfterRestart.connect(app, store, AfterRestart.UPDATE)
                    }
                }
                runCatching { UpdateRun.folder(app).deleteRecursively() }
                runCatching { told(app, store) }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun told(app: Context, store: SettingsStore) {
        val kept = AppReleaseInfo.fromJson(store.updateOffer.first()) ?: return
        val installed = BuildConfig.VERSION_NAME
        if (isNewerVersion("v$installed", kept.versionTag)) return
        store.dropUpdateOffer()
        if (kept.version == installed) {
            BackgroundNotice.post(
                app, CsqttConstants.Notifications.UPDATED_NOTIFICATION_ID, app.getString(R.string.update_done, installed),
                app.getString(R.string.update_done_sub), tone = com.csqtt.client.ui.design.Tone.Done,
            )
        }
    }

    companion object {
        const val ACTION_ANSWER = "com.csqtt.client.UPDATE_ANSWER"
    }
}
