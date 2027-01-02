package com.csqtt.client

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
class CsqttApplication : Application() {
    /** What outlives the screens (§4.2 rules 8 and 9): made once, with the process. */
    internal val owners by lazy { AppOwners(this) }

    /**
     * Card p3-phone-2 (R3; the operator, 2026-12-15 point 3: «make sure we're not using more RAM than we should»): the app's
     * screens went out of sight — the apps' icons and list «Маршруты» read are dropped (up to ~4.4 MB of bitmaps kept for the
     * process's life, which a VPN keeps for hours). The next «Маршруты» reads them again ahead, as it does in a new process.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) com.csqtt.client.ui.routes.dropAppsRead()
    }

    override fun onCreate() {
        super.onCreate()
        // B5g: the log's tail an earlier process left goes in front of this one's; a crash writes this one's
        LogTail.restore(this)
        val crashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                TunnelManager.updateLog(
                    "app_crash",
                    "✗ Сбой приложения: ${error.javaClass.name}: ${error.message.orEmpty().take(300)}",
                    99,
                    true,
                )
                LogTail.saveNow()
            }
            crashHandler?.uncaughtException(thread, error)
        }
        // the 2.5 deploy's own log, in the app's external files: nothing writes it since P3 B4a, and what it held of
        // a server's output is not left behind
        runCatching { java.io.File(getExternalFilesDir(null) ?: filesDir, "errors.log").delete() }
        // made with the process: what the deploy kept for a VPS — a question, a run under way, a result — stands before
        // any screen is drawn; and a question nobody is looking at is in the notifications («Требуется ваше внимание»)
        ServerAttention.watch(this, owners, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        // a run that ended well is said once, where the user is (§0 item 26)
        ServerNews.watch(this, owners, CoroutineScope(SupervisorJob() + Dispatchers.Main))

        // The QS tile and the widgets follow the tunnel from process start, not from MainActivity:
        // a tile or widget tap starts the process too, and the tile is refreshed only on request.
        TunnelManager.initObservers(this)
        TunnelDial.core = TunnelDial.Running
        PanelSsh.phone = object : PanelSsh.Phone {
            private val store = SettingsStore(this@CsqttApplication)
            override val pins = SshHostKeyStore(this@CsqttApplication)
            override fun access(profile: Int) = kotlinx.coroutines.runBlocking { store.panelVpsAccess(profile) }
        }
        ShareManager.begin(this)
        AfterRestart.follow(this)
        ShareLoan.running = true
        if (ShareLoan.begun) AfterRestart.endedByAnother(this)

        // B5h2 (verify N1): a captcha need lives in one process; a notice an earlier process left (an app update, a crash)
        // is no question any more, and its «Отменить и выключить» would stop a run the system restored
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .cancel(CsqttConstants.Notifications.CAPTCHA_NOTIFICATION_ID)
        }

        val settingsStore = SettingsStore(this)
        // B5h1: the cause of a stop an earlier process recorded is the state again, unless a run began meanwhile
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            TunnelManager.restoreStoppedCause(runCatching { settingsStore.lastStopCause.first() }.getOrNull())
        }
        // a run that waits for a way into the calls goes on with the account the moment one is selected (card p3-small-262)
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            settingsStore.vkSelectedAccount.distinctUntilChanged().collect { if (it.isNotBlank()) TunnelManager.onVkAccountSelected() }
        }
        // a stop a VK account ends (no account, none selected, VK refusing the run's) ends when one is selected — a sign-in,
        // a paste, a pick in the list, a settings file — or, for those that ask to choose, when none is left: whichever
        // comes first, the stop or the account (TunnelManager.endStopAnAccountResolves reads the store afresh)
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            kotlinx.coroutines.flow.combine(TunnelManager.failure, settingsStore.vkSelectedAccount, settingsStore.vkAccounts) { stop, account, accounts ->
                Triple(stop, account, accounts.isEmpty())
            }.collect { (stop, account, none) ->
                if (stop != null && (account.isNotBlank() || none) && StopCause.accountResolves(stop)) {
                    TunnelManager.endStopAnAccountResolves(this@CsqttApplication)
                }
            }
        }
    }
}
