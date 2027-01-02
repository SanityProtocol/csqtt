package com.csqtt.client

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * «Подключаться после перезагрузки» (csqtt 2.6.1 item 48): the phone restarted with the tunnel on, a Wi-Fi pause included,
 * and the run comes back as Android's own restart of the service brings it back ([TunnelService.ACTION_AFTER_RESTART]). The
 * receiver is off in the manifest and on only with the switch, so without it nothing of the tunnel starts at a boot. Android
 * says «booted» after the first unlock, and lets a `specialUse` service start then (Android 15 and newer refuse it to some types).
 */
class AfterRestart : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        val pending = goAsync()
        TunnelManager.scope.launch {
            try {
                runCatching {
                    val store = SettingsStore(app)
                    // the stored cause: this process may not have read it yet. One there means the tunnel was off before the restart
                    if (cause(app, store, store.lastStopCause.first().ifBlank { null }) == StopCause.REBOOTED) connect(app, store)
                }.onFailure { notStarted(it) }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /** One start a process: the receiver, and the app opened before it had its turn. */
        private val asked = AtomicBoolean(false)

        /** The receiver follows the switch as stored: turned in «Настройки», or brought by a restored copy. */
        fun follow(context: Context) {
            val app = context.applicationContext
            TunnelManager.scope.launch { SettingsStore(app).connectAfterRestart.collect { runCatching { enable(app, it) } } }
        }

        /** Another app on the phone ended csqtt, and its run with it ([ShareLoan]). */
        fun endedByAnother(app: Context) {
            TunnelManager.scope.launch {
                val store = SettingsStore(app)
                if (store.tunnelWasRunning.first()) connect(app, store, ANOTHER)
            }
        }

        private fun enable(app: Context, on: Boolean) = app.packageManager.setComponentEnabledSetting(
            ComponentName(app, AfterRestart::class.java),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP,
        )

        /** Why the last run is off with no stop of its own (StopCause.systemStop), over [failure], the cause known already. */
        internal suspend fun cause(context: Context, store: SettingsStore, failure: String?): String? {
            val was = store.tunnelWasRunningState()
            return StopCause.systemStop(
                wasRunning = was.running,
                savedBoot = was.boot,
                bootNow = store.bootCount(),
                savedUpdate = was.update,
                updateNow = store.appUpdateTime(),
                userStopped = lastExitWasTheUsers(context, since = was.at),
                runOn = TunnelManager.running.value || TunnelManager.starting.value || TunnelManager.stopping.value ||
                    TunnelManager.autoPausedForWifi.value,
                failure = failure,
                stopIsSure = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            )
        }

        /** What ended the run, said in «Логи»: the phone's restart, and the two of the app's update, whose run comes back whatever the switch says. */
        internal const val PHONE = "Телефон перезагрузился"
        internal const val UPDATE = "CSQTT обновился"
        internal const val ANOTHER = "Другое приложение остановило CSQTT"
        internal const val PERMISSION = "Android закрыл CSQTT из-за разрешения на установку"

        /**
         * The run [after] ended, begun again; after a restart of the phone only if the switch is on. False: it is off, or Android
         * refused.
         */
        internal suspend fun connect(app: Context, store: SettingsStore, after: String = PHONE): Boolean {
            if (after == PHONE && !store.connectAfterRestart.first()) return false
            if (!asked.compareAndSet(false, true)) return true
            return runCatching {
                app.startForegroundService(Intent(app, TunnelService::class.java).setAction(TunnelService.ACTION_AFTER_RESTART)
                    .putExtra(TunnelService.EXTRA_AFTER, after))
            }.onFailure {
                asked.set(false)
                notStarted(it, after)
            }.isSuccess
        }

        /** Written down at once: Android ends a process that has nothing else to do. */
        private fun notStarted(why: Throwable, after: String = PHONE) {
            TunnelManager.updateLog("after_restart", "$after, а подключиться снова не удалось: ${why.message ?: why.javaClass.simpleName}", 99, true)
            LogTail.requestSave()
        }

        /**
         * Android 11 alone ends the app whose «allow from this source» is turned, and then keeps the run's service from coming back
         * while the app is behind the settings ([UpdateRun] sends the user there).
         */
        internal fun endedByInstallPermission(context: Context): Boolean = Build.VERSION.SDK_INT == Build.VERSION_CODES.R &&
            runCatching {
                context.getSystemService(android.app.ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()?.description.orEmpty().contains("REQUEST_INSTALL_PACKAGES")
            }.getOrDefault(false)

        /** Android's own «Остановить» (API 30+ records why the last process ended; review F2), of the run begun at [since] and not of one before. */
        private fun lastExitWasTheUsers(context: Context, since: Long?): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            return runCatching {
                val exit = context.getSystemService(android.app.ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return false
                (since == null || exit.timestamp >= since) && (
                    exit.reason == android.app.ApplicationExitInfo.REASON_USER_REQUESTED ||
                        exit.reason == android.app.ApplicationExitInfo.REASON_USER_STOPPED
                    )
            }.getOrDefault(false)
        }
    }
}
