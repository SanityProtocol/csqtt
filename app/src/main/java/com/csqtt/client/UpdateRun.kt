package com.csqtt.client

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException

/** How far the offered update is; null: it is only offered. */
internal sealed interface UpdateStep {
    /** Android's «allow from this source» comes first. */
    data object Allow : UpdateStep
    data class Downloading(val done: Long, val total: Long, val vpn: Boolean) : UpdateStep
    /** The file is here. [waits]: for the end of the work on a server. */
    data class Ready(val waits: Boolean = false) : UpdateStep
    data object Installing : UpdateStep
    /** [kept]: a part of the file is here, and the next try goes on from it. */
    data class Failed(val why: UpdateFail, val kept: Boolean = false) : UpdateStep
}

/**
 * The update itself (docs: the operator, 2026-12-31): download, check, install, begun by «Обновить» and by nothing else. Above
 * the screens, as the check is; nothing of it is stored: what a killed app had is read off the file in the cache. Installing ends this
 * process, and [AfterUpdate] goes on in the new one.
 */
internal object UpdateRun {
    private val state = MutableStateFlow<UpdateStep?>(null)
    val step: StateFlow<UpdateStep?> = state
    private val hiddenState = MutableStateFlow(false)
    /** The user closed the dialog over a running download or the wait for a server's work: it goes on, and its end is asked about. */
    val hidden: StateFlow<Boolean> = hiddenState

    private val lock = Any()
    /** The run whose words count; one that was left says nothing more. */
    private var current = 0
    private var job: Job? = null
    private var download: UpdateDownload? = null
    private var session = 0
    /** Android's own window was opened for [session]. */
    private var asked = false
    /** Android said a general «no» to our session: the next try goes through the phone's own installer. */
    private var refused = false

    val busy: Boolean get() = state.value.let { it is UpdateStep.Downloading || it is UpdateStep.Installing || it is UpdateStep.Ready && it.waits }

    fun folder(context: Context) = File(context.cacheDir, "update")

    fun canInstall(context: Context): Boolean = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    private fun say(run: Int, step: UpdateStep?) = synchronized(lock) {
        if (run == current) {
            state.value = step
            if (!busy) hiddenState.value = false
        }
    }

    /** The dialog of [release] is on the screen: a file that came before the app was closed is ready. */
    fun offered(context: Context, release: AppReleaseInfo) {
        val file = release.file ?: return
        synchronized(lock) { if (state.value == null && UpdateDownload(folder(context), file).whole) state.value = UpdateStep.Ready() }
    }

    fun hide() { if (busy) hiddenState.value = true }
    fun show() { hiddenState.value = false }

    /** «Отменить», «Позже», «Страница выпуска»: the run ends, what came of the file stays in the cache. */
    fun leave() {
        val going = synchronized(lock) {
            current++
            state.value = null
            hiddenState.value = false
            refused = false
            job?.cancel()
            download.also { download = null; job = null }
        }
        if (going != null) TunnelManager.scope.launch { going.stop() }
    }

    /** «Обновить», «Установить», «Повторить». [page]: there is no file for this phone that can be checked. */
    fun start(context: Context, store: SettingsStore, release: AppReleaseInfo, deploy: DeployOwner, page: () -> Unit) {
        val app = context.applicationContext
        synchronized(lock) {
            if (busy) return
            val run = ++current
            if (release.file != null && !canInstall(app)) {
                state.value = UpdateStep.Allow
                return
            }
            state.value = UpdateStep.Downloading(0, release.file?.size ?: 0, false)
            job = TunnelManager.scope.launch {
                try {
                    val file = release.file ?: AppUpdates.asked(store)
                    when {
                        file == null -> {
                            say(run, null)
                            withContext(Dispatchers.Main) { page() }
                        }
                        !canInstall(app) -> say(run, UpdateStep.Allow)
                        else -> go(app, run, file, deploy)
                    }
                } catch (left: CancellationException) {
                    throw left
                } catch (error: UpdateFailed) {
                    fail(app, run, release.file, error.why, error.message)
                } catch (error: Exception) {
                    fail(app, run, release.file, if (noRoom(error)) UpdateFail.NoRoom else UpdateFail.Refused, error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun fail(app: Context, run: Int, file: UpdateFile?, why: UpdateFail, said: String?) {
        synchronized(lock) { if (run == current && why == UpdateFail.Refused) refused = true }
        TunnelManager.updateLog("app_update", "Обновление CSQTT не вышло: ${said ?: why.name}", 99, true)
        say(run, UpdateStep.Failed(why, kept = why == UpdateFail.Network && file != null && UpdateDownload(folder(app), file).apk.length() > 0))
    }

    private suspend fun go(app: Context, run: Int, file: UpdateFile, deploy: DeployOwner) {
        val here = UpdateDownload(folder(app), file)
        synchronized(lock) { if (run == current) download = here }
        var shown = -1L
        here.run { done, vpn ->
            // a step of the bar is a hundredth: no redraw for each 64 KB
            val part = done * 100 / file.size
            if (part != shown) {
                shown = part
                say(run, UpdateStep.Downloading(done, file.size, vpn))
            }
        }
        synchronized(lock) { if (run == current) download = null }
        apkFault(installedFacts(app), apkFacts(app, here.apk), Build.VERSION.SDK_INT)?.let {
            here.apk.delete()
            throw UpdateFailed(it, "файл не подходит: ${it.name}")
        }
        val working = combine(deploy.busy, deploy.keyWork) { busy, key -> busy || key?.busy == true }
        if (working.first()) {
            say(run, UpdateStep.Ready(waits = true))
            working.first { !it }
        }
        if (!seen()) return say(run, UpdateStep.Ready())
        say(run, UpdateStep.Installing)
        endSharing()
        if (!seen()) return say(run, UpdateStep.Ready())
        if (synchronized(lock) { refused }) byPhone(app, run, here.apk) else bySession(app, run, here.apk)
    }

    /** Nothing closes the app while the user looks elsewhere. */
    private fun seen() = MainActivity.isForeground && !hiddenState.value

    /** The phone keeps the hotspot when csqtt is replaced, and its guests would go past the VPN. */
    private suspend fun endSharing() {
        if (ShareManager.state.value.let { it is ShareState.Off && !it.left }) return
        ShareManager.off()
        val off = withTimeoutOrNull(SHARE_OFF_MS) { ShareManager.state.first { it is ShareState.Off } } as? ShareState.Off
        if (off == null || off.left) throw UpdateFailed(UpdateFail.Hotspot, "точка доступа не выключилась")
    }

    @SuppressLint("RequestInstallPackagesPolicy")
    private fun bySession(app: Context, run: Int, apk: File) {
        val installer = app.packageManager.packageInstaller
        // Android answers for an old session too, and that is no answer to this run
        synchronized(lock) { if (run == current) session = 0 }
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("csqtt.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                    session.fsync(out)
                }
                val answer = PendingIntent.getBroadcast(
                    app, 0, Intent(app, AfterUpdate::class.java).setAction(AfterUpdate.ACTION_ANSWER),
                    // Android writes its answer into it
                    PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0,
                )
                // «Позже» may have come while it was written; from here on it is Android's
                val goes = synchronized(lock) { (run == current && seen()).also { if (it) { this.session = id; asked = false } } }
                if (goes) session.commit(answer.intentSender) else {
                    installer.abandonSession(id)
                    say(run, UpdateStep.Ready())
                }
            }
        } catch (error: Exception) {
            runCatching { installer.abandonSession(id) }
            throw error
        }
    }

    /** The way a file from a file manager is installed; the phone says nothing back, so the dialog stays ready for one more tap. */
    private suspend fun byPhone(app: Context, run: Int, apk: File) {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", apk)
        withContext(Dispatchers.Main) {
            app.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        say(run, UpdateStep.Ready())
    }

    /** Android's answer about the session; its «yes» has no reader, the process is gone by then. */
    fun answered(context: Context, intent: Intent) {
        val run = synchronized(lock) {
            if (session == 0 || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0) != session) return
            current
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val window = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
            val opened = window != null && MainActivity.isForeground &&
                runCatching { context.startActivity(window.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
            synchronized(lock) { asked = opened }
            // csqtt was left in the last second: the window would come over something else
            if (!opened) say(run, UpdateStep.Ready())
            return
        }
        synchronized(lock) { session = 0 }
        val google = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && intent.hasExtra(VERIFICATION)
        val said = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (saidNo(status, said) && !google) return say(run, UpdateStep.Ready())
        val why = installFault(status, if (google) intent.getIntExtra(VERIFICATION, 0) else null, said) ?: return
        fail(context.applicationContext, run, null, why, said ?: "ответ Android $status")
    }

    /**
     * Back in csqtt from Android's page or window. The page: «allow from this source» is on, and the update goes on. The window: left
     * by «Домой» it answers nothing, and csqtt would wait for it for ever.
     */
    fun returned(context: Context, resume: () -> Unit) {
        val run = synchronized(lock) { current }
        when {
            state.value == UpdateStep.Allow -> if (canInstall(context)) resume()
            state.value == UpdateStep.Installing && asked -> TunnelManager.scope.launch {
                delay(UNANSWERED_MS)
                if (state.value == UpdateStep.Installing) say(run, UpdateStep.Ready())
            }
        }
    }

    /** What a new process starts with, and a step of a test's choice. */
    @androidx.annotation.VisibleForTesting
    fun showForTest(step: UpdateStep?) {
        leave()
        state.value = step
    }

    private fun noRoom(error: Throwable) = generateSequence(error) { it.cause }.take(8).any {
        it is ErrnoException && it.errno == OsConstants.ENOSPC || it is IOException && it.message.orEmpty().contains("not enough space", ignoreCase = true)
    }

    private const val SHARE_OFF_MS = 20_000L
    /** Longer than a slow phone installs: «Готово» over an install that goes on asks for a second one. */
    private const val UNANSWERED_MS = 60_000L
    private const val VERIFICATION = "android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON"
}

/** The user's own «no» in Android's window, by Android's words [said]: a phone's protection against apps answers with the same status. */
internal fun saidNo(status: Int, said: String?): Boolean = status == PackageInstaller.STATUS_FAILURE_ABORTED && !protection(said)

private fun protection(said: String?) = said.orEmpty().contains("INSTALL_FAILED_VERIFICATION")

/**
 * What Android's «no» means for the user; [verification]: its reason, when Google's check of the developer stopped it (1: no network
 * for it); [said]: its own words, for the statuses that hold several reasons.
 */
internal fun installFault(status: Int, verification: Int?, said: String? = null): UpdateFail? = when {
    status == PackageInstaller.STATUS_SUCCESS -> null
    verification != null && verification != 1 -> UpdateFail.Google
    status == PackageInstaller.STATUS_FAILURE_BLOCKED || protection(said) -> UpdateFail.Blocked
    status == PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateFail.NoRoom
    status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE && said.orEmpty().contains("OLDER_SDK") -> UpdateFail.OldAndroid
    else -> UpdateFail.Refused
}
