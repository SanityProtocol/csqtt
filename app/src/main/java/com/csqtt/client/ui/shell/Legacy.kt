package com.csqtt.client.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CSQTTTypography
import com.csqtt.client.CsqttConstants
import com.csqtt.client.HomeLayout
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelAuthSnapshot
import com.csqtt.client.TunnelManager
import com.csqtt.client.connectionStore
import com.csqtt.client.pickProfile
import com.csqtt.client.FormRefusal
import com.csqtt.client.RefusalKind
import com.csqtt.client.RefusedProfile
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.home.HomeTab
import com.csqtt.client.ui.legacy.ExceptionsTab
import com.csqtt.client.ui.legacy.FloatingToolbar
import com.csqtt.client.ui.legacy.LogsTab
import com.csqtt.client.ui.legacy.design.CsqttDarkExtendedColors
import com.csqtt.client.ui.legacy.design.CsqttLightExtendedColors
import com.csqtt.client.ui.legacy.design.CsqttMaterialShapes
import com.csqtt.client.ui.legacy.design.LocalCsqttExtendedColors
import com.csqtt.client.ui.server.ServerQuestionCards
import com.csqtt.client.ui.server.ServerTab
import com.csqtt.client.ui.tunnel.TunnelTab
import com.csqtt.client.ui.tunnel.leftNoteEpoch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/*
 * Classic's screens inside the new shell (P3-PLAN §1.1). Each tab's card replaces its screen here and deletes it; B7
 * deletes this file with what is left.
 */

/** Classic's screens keep what they were drawn for until they go: a pinned font scale, their Material shapes and type. */
@Composable
internal fun LegacyFrame(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val pinned = remember(density.density) { Density(density.density, 1f) }
    CompositionLocalProvider(
        LocalCsqttExtendedColors provides if (Csq.colors.isDark) CsqttDarkExtendedColors else CsqttLightExtendedColors,
        LocalDensity provides pinned,
    ) {
        MaterialTheme(
            colorScheme = MaterialTheme.colorScheme, typography = CSQTTTypography, shapes = CsqttMaterialShapes,
            content = content,
        )
    }
}

/** A map of short texts in the screen's saved state, key and value in turn. */
private val StringMapSaver = listSaver<SnapshotStateMap<String, String>, String>(
    save = { map -> map.flatMap { (key, value) -> listOf(key, value) } },
    restore = { saved -> mutableStateMapOf<String, String>().apply { saved.chunked(2).forEach { (key, value) -> put(key, value) } } },
)

/** A tab's screen: the new design's where its card is done, else classic's in its frame. */
@Composable
internal fun LegacyTab(tab: Tab, homeLayout: HomeLayout) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val forms = rememberSaveableStateHolder()
    // the open profile, and the store's epoch read with it: the epoch changes when a slot's profile is replaced (delete,
    // add, restore), and the old profile's edited form must not come back, and be stored, into the new one
    val auth by store.tunnelAuthSnapshot.collectAsStateWithLifecycle(initialValue = TunnelAuthSnapshot())
    // «Главная» is the connection's (card p3-list-notes): the profile a start connects, which «Туннель» need not be
    // showing — a profile opened there is only looked at (the operator, 2026-11-29)
    val context = LocalContext.current.applicationContext
    val connection = remember(context) { connectionStore(context) }
    val homeAuth by connection.tunnelAuthSnapshot.collectAsStateWithLifecycle(initialValue = TunnelAuthSnapshot())
    // the drafts of «Туннель» that left with their screen (draftLeft), by field: kept here, above the form, because the
    // form's own saved state is written before its fields' last commit runs. Saved with the screen, as the drafts
    // they speak of are: a note that died with the process would let its draft come back
    val tunnelLeft = rememberSaveable(saver = StringMapSaver) { mutableStateMapOf<String, String>() }
    LaunchedEffect(auth.isLoaded, auth.epoch) {
        // a form of another epoch is never drawn again: its notes go
        if (auth.isLoaded) tunnelLeft.keys.filter { leftNoteEpoch(it) != auth.epoch }.forEach(tunnelLeft::remove)
    }
    // a start refused for a profile's settings opens «Туннель» on what that profile lacks: the count of them, and
    // whose the last one was — the slot, and the profile that held it as the slot read then ([RefusedProfile]). The
    // marks are that profile's: they follow it through what its own form writes, stay whatever is added or deleted
    // beside it, and go with it — another profile's form is not full of errors for it, the next one to take the slot
    // neither
    var tunnelValidationRequest by rememberSaveable { mutableIntStateOf(0) }
    var tunnelValidationProfile by rememberSaveable { mutableIntStateOf(-1) }
    var tunnelValidationAdded by rememberSaveable { mutableLongStateOf(0L) }
    var tunnelValidationInUse by rememberSaveable { mutableStateOf(false) }
    var tunnelValidationEpoch by rememberSaveable { mutableIntStateOf(0) }
    // what was refused was a pick (a list's, whose message's «Открыть» led here, or «Сменить»'s): the line over the form
    // says so, and the refusal is over once that profile is picked
    var tunnelValidationPick by rememberSaveable { mutableStateOf(false) }
    val marked = auth.isLoaded && tunnelValidationProfile == auth.profile
    val refused = if (marked) {
        RefusedProfile(tunnelValidationAdded, tunnelValidationInUse, tunnelValidationEpoch).seenAs(auth.addedAt, auth.inUse, auth.epoch)
    } else {
        null
    }
    LaunchedEffect(auth.isLoaded, auth.profile, refused) {
        when {
            !auth.isLoaded || tunnelValidationProfile < 0 -> Unit
            // another profile is open: the marks wait for theirs — unless theirs was an empty form, which is no
            // profile once it is left (nothing leads back to it, and what «+» makes in its slot is a new one)
            !marked -> if (!tunnelValidationInUse) tunnelValidationProfile = -1
            // seen gone from its slot, the refused profile takes its marks with it for good
            refused == null -> tunnelValidationProfile = -1
            else -> {
                tunnelValidationAdded = refused.added
                tunnelValidationInUse = refused.inUse
                tunnelValidationEpoch = refused.epoch
            }
        }
    }
    // A refusal that was not asked from Home: «Переподключить», in the shell, with settings a start would refuse (card
    // p3-apply-bar), and a pick the check refused, a list's, «Сменить»'s (card p3-list-pick). It marks the open
    // profile's form as Home's refused start does, once that profile is the one named. Taken, the owner drops it;
    // one taken before the screen was made again is not taken twice
    val refusals = LocalOwners.current.refusals
    val refusal by refusals.current.collectAsStateWithLifecycle()
    var refusalTaken by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(refusal, auth.isLoaded, auth.profile) {
        val asked = refusal ?: return@LaunchedEffect
        if (asked.id == refusalTaken || !auth.isLoaded || auth.profile != asked.profile) return@LaunchedEffect
        refusalTaken = asked.id
        tunnelValidationProfile = auth.profile
        tunnelValidationAdded = auth.addedAt
        tunnelValidationInUse = auth.inUse
        tunnelValidationEpoch = auth.epoch
        tunnelValidationPick = asked.kind == RefusalKind.Pick
        tunnelValidationRequest += 1
        refusals.taken(asked.id)
    }
    // A pick's refusal is over once its profile is the connection (FormRefusal.pickIsOver). Asked here, under every
    // tab, so it goes whichever screen the pick is made on: a tap on «Главная» with the form out of sight too
    val connectionProfile by store.connectionProfile.collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(connectionProfile, tunnelValidationPick, tunnelValidationProfile) {
        if (FormRefusal.pickIsOver(tunnelValidationPick, tunnelValidationProfile, connectionProfile)) {
            tunnelValidationProfile = -1
            tunnelValidationPick = false
        }
    }
    // «Дополнительно» of «Туннель» stays open from one profile to the next: it is how the screen is read, not a profile's
    var tunnelMoreOpen by rememberSaveable { mutableStateOf(false) }

    // «Главная» and «Туннель» are the new design's (B1, B3): outside classic's frame, with the system's font scale
    if (tab == Tab.Home || tab == Tab.Tunnel) {
        when {
            !auth.isLoaded || !homeAuth.isLoaded -> Spacer(Modifier.fillMaxSize())
            // one Home for every profile: a pick in its list changes what it shows, it does not make the screen again
            tab == Tab.Home -> forms.SaveableStateProvider("home") {
                HomeTab(
                    auth = homeAuth,
                    layout = homeLayout,
                    onInvalidConfiguration = {
                        // the start was refused for the CONNECTION's settings: «Туннель» shows that profile, with what
                        // its form lacks — whichever one was being looked at there. On the app's scope: asked for, the
                        // store is written whatever becomes of the screen
                        val refusedFor = homeAuth
                        tunnelValidationProfile = refusedFor.profile
                        tunnelValidationAdded = refusedFor.addedAt
                        tunnelValidationInUse = refusedFor.inUse
                        tunnelValidationEpoch = refusedFor.epoch
                        tunnelValidationPick = false
                        tunnelValidationRequest += 1
                        // the store is told before the tab is shown (the review's F6); the screens learn of it from the
                        // store's own flow, a moment later
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            store.showConnection()
                            nav.select(Tab.Tunnel)
                        }
                    },
                )
            }
            // a form's saved state is its profile's: one profile's draft never reaches another
            else -> forms.SaveableStateProvider("tunnel:${auth.profile}:${auth.epoch}") {
                TunnelTab(
                    auth, auth.epoch,
                    left = tunnelLeft,
                    validationRequest = if (refused != null) tunnelValidationRequest else 0,
                    validationPick = tunnelValidationPick,
                    moreOpen = tunnelMoreOpen, onMoreOpen = { tunnelMoreOpen = it },
                )
            }
        }
        return
    }
    // «Сервер» is the new design's too (B4a): the VPS records, whichever profile is open
    if (tab == Tab.Server) {
        forms.SaveableStateProvider("server") { ServerTab() }
        return
    }
    if (tab == Tab.Logs) {
        // K0: a question of «Сервер» is seen from «Логи» too (the canvas, F-PendingChoice), over classic's tab until B6a
        Column(Modifier.fillMaxSize()) {
            ServerQuestionCards(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
            Box(Modifier.weight(1f)) { LegacyFrame { forms.SaveableStateProvider("logs") { LogsTab() } } }
        }
        return
    }
    LegacyFrame { forms.SaveableStateProvider("routes") { LegacyRoutes(store) } }
}

@Composable
private fun LegacyRoutes(store: SettingsStore) {
    val excluded by store.excludedApps.collectAsStateWithLifecycle(initialValue = SettingsStore.cachedExcludedApps ?: "")
    val whitelist by store.whitelistApps.collectAsStateWithLifecycle(initialValue = SettingsStore.cachedWhitelistApps ?: "")
    val showSystemApps by store.showSystemApps.collectAsStateWithLifecycle(initialValue = false)
    val isWhitelist by store.isWhitelist.collectAsStateWithLifecycle(initialValue = SettingsStore.cachedIsWhitelist ?: false)
    val serverRoutingActive by TunnelManager.serverRoutingActive.collectAsStateWithLifecycle()
    ExceptionsTab(
        settingsStore = store,
        savedExcluded = excluded,
        savedWhitelist = whitelist,
        showSystemApps = showSystemApps,
        isWhitelist = isWhitelist,
        serverRoutingActive = serverRoutingActive,
    )
}

/**
 * What classic's main screen did beside drawing: the pause after a stop before the next start, and «Логи» read. At the
 * root, beside the shell, so it runs whatever is on screen.
 */
@Composable
internal fun LegacyEffects() {
    val tab = LocalNav.current.tab
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val pausedOnWifi by TunnelManager.autoPausedForWifi.collectAsStateWithLifecycle()
    var wasRunning by remember { mutableStateOf(running) }
    LaunchedEffect(running, pausedOnWifi) {
        if (wasRunning && !running && !pausedOnWifi) {
            TunnelManager.startCooldown(CsqttConstants.Timeouts.VPN_PERMISSION_COOLDOWN_MS)
        }
        wasRunning = running
    }
    LaunchedEffect(tab) {
        if (tab == Tab.Logs) TunnelManager.clearUnreadErrors()
    }
}

/**
 * Classic's header buttons and the «Настройки» dialog they open, in the shell's header: composed once, so the dialog no
 * longer closes with the tab it was opened on (U6). [onOpenServer] is the way to «Сервер» for a user without one.
 */
@Composable
internal fun LegacyHeaderActions(themeMode: String, onOpenServer: (() -> Unit)?) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeProfile by store.activeProfile.collectAsStateWithLifecycle(initialValue = 0)
    val autoPauseOnWifi by store.autoPauseOnWifi.collectAsStateWithLifecycle(initialValue = false)
    LegacyFrame {
        FloatingToolbar(
            settingsStore = store,
            activeProfile = activeProfile,
            onActiveProfileChange = { profile -> scope.launch { pickProfile(context, store, profile) } },
            currentTheme = themeMode,
            onThemeChange = { mode -> scope.launch { store.saveThemeMode(mode) } },
            autoPauseOnWifi = autoPauseOnWifi,
            onAutoPauseOnWifiChange = { enabled -> scope.launch { store.saveAutoPauseOnWifi(enabled) } },
            onOpenServer = onOpenServer,
            onAddProfile = { nav.open(Routes.addProfile()) },
        )
    }
}
