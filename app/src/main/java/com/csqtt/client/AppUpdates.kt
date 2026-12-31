package com.csqtt.client

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * M-91 (B5g): the update check's owner, above the screens (APP-PLAN §4.2 rule 8). The hourly check while the app is on
 * screen and «Проверить» of «Настройки» both run here, and an offer stays in [offer] until it is answered — and in the
 * store with it (P3 B6b-2), so a recreate, a tab change or a process death loses neither the offer nor the button's check.
 * The answers' store writes run in the app's scope.
 */
internal object AppUpdates {
    private const val POSTPONE_MS = 24L * 60L * 60L * 1000L
    // the store's mark of a failed check, which «Настройки» reads as «Не удалось проверить»; not shown as it is
    private const val CHECK_FAILED = "failed"

    private val offerState = MutableStateFlow<AppReleaseInfo?>(null)
    /** A newer release the user has not answered yet: the dialog. */
    val offer: StateFlow<AppReleaseInfo?> = offerState
    private val checkingState = MutableStateFlow(false)
    /** The button's check is running. */
    val checking: StateFlow<Boolean> = checkingState
    private val restored = AtomicBoolean(false)

    /**
     * The offer a process death left unanswered, shown again at the activity's first start in this process, without the
     * network (K1). One the installed build has caught up with is dropped. No postpone check: a kept offer exists only
     * until it is answered, and the postpone was weighed before it was offered — «Проверить» offers a postponed version on
     * purpose.
     */
    suspend fun restore(store: SettingsStore, localVersion: String) {
        if (!restored.compareAndSet(false, true)) return
        val kept = AppReleaseInfo.fromJson(store.updateOffer.first()) ?: return
        if (keptOfferStands(localVersion, kept)) offerState.compareAndSet(null, kept) else store.dropUpdateOffer()
    }

    /**
     * Whether a kept offer is still one this build's own check could make (M-91): newer than the build, and a prerelease
     * only for a prerelease build — a beta's offer left unanswered is dropped by the stable build installed over it (the
     * review's F1 of B6b-2).
     */
    internal fun keptOfferStands(localVersion: String, kept: AppReleaseInfo): Boolean =
        isNewerVersion(localVersion, kept.versionTag) && (!kept.prerelease || AppVersion.parse(localVersion)?.isPrerelease == true)

    /** The hourly check: a newer release is offered unless the user postponed that version. */
    suspend fun checkAutomatic(store: SettingsStore, localVersion: String, reason: String) {
        val checkedAt = System.currentTimeMillis()
        val known = store.updateLatestVersion.first()
        val result = fetchLatestRelease(localVersion)
        val latest = result.getOrNull()
        store.saveUpdateState(checkedAt, latest?.versionTag ?: known.takeIf { result.isFailure }.orEmpty(),
            if (result.isFailure) CHECK_FAILED else "")
        if (latest == null || !isNewerVersion(localVersion, latest.versionTag)) return
        val postponed = isPostponed(latest.versionTag, store.updatePostponeVersion.first(), store.updatePostponeUntil.first(), checkedAt)
        Log.i("CSQTT", "Update check: local=$localVersion remote=${latest.versionTag} postponed=$postponed reason=$reason")
        // a download that runs is for the release it was asked for
        if (!postponed && !UpdateRun.busy) offer(store, latest)
    }

    /**
     * «Проверить»: in the app's scope, so leaving «Настройки» does not cancel it; a postponed version is offered. A newer
     * release opens the dialog; any other result is [answer]ed in words, for the shell's message.
     */
    fun checkNow(context: Context, store: SettingsStore, localVersion: String, answer: (String) -> Unit) {
        if (!checkingState.compareAndSet(expect = false, update = true)) return
        val app = context.applicationContext
        TunnelManager.scope.launch {
            try {
                val checkedAt = System.currentTimeMillis()
                val known = store.updateLatestVersion.first()
                val result = fetchLatestRelease(localVersion)
                val latest = result.getOrNull()
                store.saveUpdateState(checkedAt, latest?.versionTag ?: known.takeIf { result.isFailure }.orEmpty(),
                    if (result.isFailure) CHECK_FAILED else "")
                val message = when {
                    result.isFailure -> failureMessage(app, known)
                    latest == null -> app.getString(R.string.update_none_published)
                    isNewerVersion(localVersion, latest.versionTag) -> null.also { if (UpdateRun.busy) UpdateRun.show() else offer(store, latest) }
                    else -> app.getString(R.string.update_is_latest, latest.versionTag.removePrefix("v"))
                }
                if (message != null) withContext(Dispatchers.Main) { answer(message) }
            } finally {
                checkingState.value = false
            }
        }
    }

    /** «Позже» holds that version back for a day; a newer one, or the day's end, brings the dialog again. */
    internal fun isPostponed(version: String, postponedVersion: String, postponedUntil: Long, now: Long): Boolean =
        version == postponedVersion && now < postponedUntil

    private fun failureMessage(context: Context, known: String): String {
        val waitMs = updateCooldownRemainingMs()
        return when {
            waitMs > 0 -> context.getString(R.string.update_rate_limited, ((waitMs + 59_999) / 60_000).toInt())
            known.isNotBlank() -> context.getString(R.string.update_failed_known, known.removePrefix("v"))
            else -> context.getString(R.string.update_failed)
        }
    }

    private suspend fun offer(store: SettingsStore, release: AppReleaseInfo) {
        store.saveUpdateOffer(release.toJson())
        if (offerState.value?.versionTag != release.versionTag) UpdateRun.leave()
        offerState.value = release
    }

    /** The file of an offer kept with none (an earlier version's), asked for once more; null: there is none, or no answer. */
    suspend fun asked(store: SettingsStore): UpdateFile? {
        val latest = fetchLatestRelease("v${BuildConfig.VERSION_NAME}").getOrNull()?.takeIf { it.file != null } ?: return null
        store.saveUpdateOffer(latest.toJson())
        offerState.value = latest
        return latest.file
    }

    /** «Позже» (and Back, and a tap beside the dialog): it closes now; this version waits a day; the kept offer goes with it. */
    fun postpone(store: SettingsStore, release: AppReleaseInfo) {
        UpdateRun.leave()
        offerState.value = null
        TunnelManager.scope.launch {
            store.saveUpdatePostponeDroppingOffer(version = release.versionTag, until = System.currentTimeMillis() + POSTPONE_MS)
        }
    }

    /** The release's page is opened instead: the dialog closes now. The next hourly check offers it again until installed. */
    fun toPage(store: SettingsStore) {
        UpdateRun.leave()
        offerState.value = null
        TunnelManager.scope.launch { store.dropUpdateOffer() }
    }

    /** An offer put up as a check would, for a device test of what a check alone can offer (a prerelease's chip). */
    @androidx.annotation.VisibleForTesting
    fun showForTest(release: AppReleaseInfo) {
        offerState.value = release
    }

    /** What a new process starts with: no offer in memory. For the test of the offer outliving its process. */
    @androidx.annotation.VisibleForTesting
    fun forget() {
        UpdateRun.showForTest(null)
        offerState.value = null
        restored.set(false)
    }
}
