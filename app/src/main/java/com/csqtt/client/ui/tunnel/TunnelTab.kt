package com.csqtt.client.ui.tunnel

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.AddressIssue
import com.csqtt.client.CsqttConstants
import com.csqtt.client.FixedSettings
import com.csqtt.client.FormRefusal
import com.csqtt.client.LinkIssue
import com.csqtt.client.LinkNote
import com.csqtt.client.PasswordIssue
import com.csqtt.client.ProfileEntry
import com.csqtt.client.ProfileKind
import com.csqtt.client.ProfileModeAction
import com.csqtt.client.ProfileScope
import com.csqtt.client.R
import com.csqtt.client.RefusalKind
import com.csqtt.client.RefusalLine
import com.csqtt.client.ReceivedHashes
import com.csqtt.client.RunKey
import com.csqtt.client.RunUses
import com.csqtt.client.RunView
import com.csqtt.client.SettingsStore
import com.csqtt.client.SourceCalls
import com.csqtt.client.AccountNeed
import com.csqtt.client.ServerWay
import com.csqtt.client.Provider
import com.csqtt.client.DionAccounts
import com.csqtt.client.Held
import com.csqtt.client.OwnProviders
import com.csqtt.client.Whose
import com.csqtt.client.accountRows
import com.csqtt.client.OwnLine
import com.csqtt.client.ownCall
import com.csqtt.client.ownProviderLine
import com.csqtt.client.ownWarnChoices
import com.csqtt.client.linksWarnChoices
import com.csqtt.client.callsNote
import com.csqtt.client.CallsNote
import com.csqtt.client.VkAccess
import com.csqtt.client.CallLinks
import com.csqtt.client.VkIdentity
import com.csqtt.client.VkAccounts
import com.csqtt.client.TunnelAuthSnapshot
import com.csqtt.client.TunnelIssues
import com.csqtt.client.TunnelManager
import com.csqtt.client.ServerCallsWord
import com.csqtt.client.VkHashValidationCodec
import com.csqtt.client.VkHashValidationStatus
import com.csqtt.client.draftLeft
import com.csqtt.client.draftStands
import com.csqtt.client.hashesAStartUses
import com.csqtt.client.linkNote
import com.csqtt.client.noticeTime
import com.csqtt.client.profileModeAction
import com.csqtt.client.splitHostPort
import com.csqtt.client.tunnelIssues
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.LockedLine
import com.csqtt.client.ui.components.NowLine
import com.csqtt.client.ui.components.SecretField
import com.csqtt.client.ui.components.Select
import com.csqtt.client.ui.components.SettingRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.wayCannotStart
import com.csqtt.client.ui.legacy.utils.CsqttLink
import com.csqtt.client.ui.legacy.utils.isValidTunnelPassword
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalRun
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.NavModel
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.client.ui.shell.showRefused
import com.csqtt.client.pickUnlessItEndsTheTunnel
import com.csqtt.client.ui.profiles.profileKindIcon
import com.csqtt.client.ui.profiles.profileKindName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** A profile's own store: what a screen of the «Туннель» family reads and writes is that profile's, whichever is open. */
@Composable
internal fun rememberProfileStore(profile: Int): SettingsStore {
    val context = LocalContext.current.applicationContext
    return remember(profile) { SettingsStore(context, ProfileScope.Fixed(profile)) }
}

/**
 * The form's two secrets while they are typed live in memory only ([SecretDrafts]): the password, and the link, which
 * holds one. A draft is the profile's the form was drawn for ([epoch]): the next profile to take the slot starts clean.
 */
internal fun passwordDraftKey(profile: Int, epoch: Int) = "tunnel:$profile:$epoch:password"

internal fun linkDraftKey(profile: Int, epoch: Int) = "tunnel:$profile:$epoch:link"

/** Where the stored value a secret's draft was typed over is kept, beside the draft (see [draftStands]). */
internal fun draftBaseKey(key: String) = "$key:base"

/**
 * Where the draft an address or a port field left with is noted ([draftLeft]), under the profile and the epoch of its
 * form. The draft itself is in the tab's saved state, and that is written before the field's last commit runs when the
 * tab goes: the note is how that copy is known for what it is when it comes back. The notes are kept by the shell, in
 * the screen's saved state as the drafts are, so the two are restored together after the process was killed.
 */
internal fun addressLeftKey(profile: Int, epoch: Int) = "tunnel:$profile:$epoch:address:left"

internal fun portLeftKey(profile: Int, epoch: Int) = "tunnel:$profile:$epoch:port:left"

/** The epoch of the form a note was made for, or null for a key that is no note's. */
internal fun leftNoteEpoch(key: String): Int? = key.split(':').takeIf { it.size == 5 && it[0] == "tunnel" && it[4] == "left" }?.get(2)?.toIntOrNull()

/** What a port field's text is read as when it is no number: no port the store can hold, so the draft stands. */
private const val NO_PORT = -1

/** The profile's own hashes as stored: one string, split by commas or spaces. */
internal fun storedHashes(raw: String): List<String> = raw.split(Regex("[,\\s\\n]+")).map(String::trim).filter(String::isNotEmpty)

/**
 * What the «Туннель» tab's cards are given: one profile as stored, and what follows from it. [access] is the way to VK
 * in force — the profile's own, or the API on an old link's own token ([linkTokenActive]), which has no field to say it.
 */
internal class TunnelView(
    val profile: Int,
    /** The epoch the form was drawn under: what its writes and its drafts are told apart by once the slot is another's. */
    val epoch: Int,
    val store: SettingsStore,
    val linkMode: Boolean,
    val access: VkAccess,
    /** The phone has a selected VK account: the one every connection makes its calls with. */
    val vkTokenActive: Boolean,
    val vkUserId: String,
    /** The phone holds VK accounts, whether or not one of them is selected (VK refused the one that was). */
    val accountsListed: Boolean,
    /** The owner's set a participant connects with: what the server last sent, else the link's own. */
    val ownerHashes: List<String>,
    val removedOwner: Set<String>,
    /** The profile's own hashes that count: long enough, not known dead. */
    val ownCount: Int,
    /** How many hashes a start would connect with ([hashesAStartUses]): what the «Потоки» zones are counted over. */
    val startHashes: Int,
    val results: Map<String, VkHashValidationStatus>,
    /** The VK links the profile has in use, the ones a check found dead too: tells «none» from «none works» at a [startHashes] of 0. */
    val vkLinks: Int,
    val running: Boolean,
    /**
     * The run, when the tunnel is on for this profile, and null when it is not (card p3-apply-bar). What is changed
     * here is read when a run starts, so under a running tunnel it is for the next connection: nothing is held (the
     * operator, 2026-11-27), the bar over the tabs says what applies the changes, and a row whose choice the run has
     * not taken says what it uses now ([now]). A change made for another profile is that profile's own next start, with
     * nothing to say.
     */
    val run: RunView?,
    val issues: TunnelIssues,
    /** The `calls` of the link a link's profile holds (§4a; card p3-vk-server-calls): what its server offers. */
    val linkCalls: String? = null,
    /** «Авторизация» of the profile (card p3-teams-guests). */
    val identity: VkIdentity = VkIdentity.Auto,
    /** D10: the way the profile's server names, and whether the user picked another. */
    val serverWay: ServerWay = ServerWay(VkAccess.Around, picked = false),
    /** Card p3-teams-links: the profile holds a VK Teams link a guest can join (SourceCalls.teamsHeld) — its own or the server's. */
    val teamsHeld: Boolean = false,
    /** Card p3-dion: «Провайдер» a run takes ([Provider]), the server's, and whether the user picked one. */
    val provider: String = Provider.VK,
    val serverProv: String = Provider.VK,
    val provPicked: Boolean = false,
    /** Card p3-controls-app: what the server's owner set for everyone, and the picks of the failure screen over it. */
    val fixed: FixedSettings = FixedSettings(),
    /** Card p3-dion: the profile holds a Dion room (SourceCalls.dionHeld): Dion can be the reserve. */
    val dionHeld: Boolean = false,
    /** Card p3-dion-account: the phone's Dion accounts, the selected one's key ("" for none), and whether it can serve an own call. */
    val dionAccounts: List<DionAccounts.Entry> = emptyList(),
    val dionSelected: String = "",
    val dionUsable: Boolean = false,
) {
    /**
     * What the profile holds for a run (card p3-dion, [Held]): the one input of the way's rules on this screen. Under «Свой
     * звонок» the phone's own two accounts ([ownCall], card p3-dion-account).
     */
    val held: Held get() = if (access == VkAccess.Around) {
        own.held(vkTokenActive, identity)
    } else {
        Held(teams = teamsHeld, vk = startHashes > 0, dion = dionHeld, dionFirst = provider == Provider.DION)
    }

    /** «Свой звонок»'s providers for the profile's «Провайдер» as the run would take them. */
    val own: OwnProviders get() = ownCall(provider, identity, vkTokenActive, dionUsable)

    val ownerInUse: Int get() = ownerHashes.count { it !in removedOwner }

    /** The server's VK Teams links in use (card p3-teams-links): T6c's count. */
    val ownerTeamsInUse: Int get() = ownerHashes.count { it !in removedOwner && CallLinks.isTeams(it) }

    /** The tunnel is on for this profile. */
    val runsHere: Boolean get() = run != null

    /** The run has not taken this profile's [key]: it waits for a reconnect. */
    fun waits(key: RunKey): Boolean = run?.let { key in it.keys } == true

    /** What the run uses of [key]'s setting, when it has not taken the profile's — to be said as «Сейчас: …» — else null. */
    fun <T> now(key: RunKey, value: (RunUses) -> T): T? = run?.takeIf { key in it.keys }?.let { value(it.uses) }
}

/**
 * «Туннель» (the canvas, F-Tunnel and its states): the open profile's connection — its own server, or the link it
 * connects by — and under «Дополнительно» how the tunnel is made. There is no «Сохранить»: a field is stored when it is
 * left, a choice when it is made. [epoch] is the store's count of replaced profiles the tab was mounted under (the tab
 * is mounted anew when it moves). [left] holds the notes of the drafts that left with their screen ([addressLeftKey]),
 * kept by the shell. [validationRequest] grows each time a start was refused for this profile's settings (0: never for
 * this one): from then on what the form lacks is said, not only what it holds wrongly. [validationPick]: what the shell
 * keeps for this profile is a pick's refusal — a list's, or «Сменить»'s — which marks the form only while the shell
 * keeps it.
 */
@Composable
internal fun TunnelTab(
    auth: TunnelAuthSnapshot,
    epoch: Int,
    left: MutableMap<String, String>,
    validationRequest: Int,
    validationPick: Boolean,
    moreOpen: Boolean,
    onMoreOpen: (Boolean) -> Unit,
) {
    val profile = auth.profile
    val store = rememberProfileStore(profile)
    val drafts = LocalOwners.current.drafts
    val entries by LocalStore.current.profileEntries.collectAsStateWithLifecycle(initialValue = emptyList())
    // Beside the profiles, before the form waits for its own values, so the top row's second line is there in the
    // form's first frame (the review's F6). Null until the store has answered: the row says nothing of the connection
    // before it knows it
    val connectionIndex by LocalStore.current.connectionProfile.collectAsStateWithLifecycle(initialValue = null)

    // null until the store has answered: nothing is drawn, and nothing corrected, from a default (§4.2 rule 3)
    val storedPeer by store.peer.collectAsStateWithLifecycle(initialValue = null)
    val storedPort by store.serverPeerPort.collectAsStateWithLifecycle(initialValue = null)
    val storedAccess by store.vkAccess.collectAsStateWithLifecycle(initialValue = null)
    // card p3-teams-guests: «Авторизация», and D10's server way with whether the user picked another
    val identity by store.vkIdentity.collectAsStateWithLifecycle(initialValue = VkIdentity.Auto)
    val serverWay by store.serverWay.collectAsStateWithLifecycle(initialValue = ServerWay(VkAccess.Around, picked = false))
    // card p3-dion: «Провайдер» as a run takes it, and the server's with whether the user picked
    val provider by store.provider.collectAsStateWithLifecycle(initialValue = Provider.VK)
    val serverProv by store.serverProv.collectAsStateWithLifecycle(initialValue = Provider.VK to false)
    val fixed by store.fixedSettings.collectAsStateWithLifecycle(initialValue = FixedSettings())
    val storedToken by store.vkAccessToken.collectAsStateWithLifecycle(initialValue = null)
    val hashesRaw by store.vkHashes.collectAsStateWithLifecycle(initialValue = "")
    val resultsJson by store.vkHashCheckResults.collectAsStateWithLifecycle(initialValue = "{}")
    val received by store.receivedHashes.collectAsStateWithLifecycle(initialValue = emptyList())
    val removedOwner by store.linkHashesRemoved.collectAsStateWithLifecycle(initialValue = emptySet())
    val vkUserId by store.vkAccessTokenUserId.collectAsStateWithLifecycle(initialValue = "")
    val emptyMode by store.emptyProfileMode.collectAsStateWithLifecycle(initialValue = null)
    // the accounts the phone holds: what the account's place is drawn from, so null until the store has answered
    val storedAccounts by store.vkAccounts.collectAsStateWithLifecycle(initialValue = null)
    // card p3-dion-account: the phone's Dion accounts and the selected one — every connection's own call on Dion
    // null until the store has answered, as VK's: a signed-in phone never flashes «Войти в Dion» (the review's F9)
    val storedDion by store.dionAccounts.collectAsStateWithLifecycle(initialValue = null)
    val dionSelected by store.dionSelected.collectAsStateWithLifecycle(initialValue = "")
    val dionUsable by store.dionUsable.collectAsStateWithLifecycle(initialValue = false)
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    // the run, when it is this profile's: read from the shell's one state of it, so the form follows the run's profile
    // whenever that changes
    val run = LocalRun.current?.takeIf { it.profile == profile }

    val peer = storedPeer
    val port = storedPort
    val savedAccess = storedAccess
    val token = storedToken
    val accounts = storedAccounts
    val dionAccounts = storedDion
    if (peer == null || port == null || savedAccess == null || token == null || accounts == null || dionAccounts == null) {
        Spacer(Modifier.fillMaxSize())
        return
    }

    // the drafts: a field shows the store's value until it is edited, and each draft is kept with the stored value it
    // was typed over (its base). The two that hold a secret are never in the saved state, their bases neither
    var addressDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var addressBase by rememberSaveable { mutableStateOf<String?>(null) }
    var portDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var portBase by rememberSaveable { mutableStateOf<Int?>(null) }
    val addressNote = addressLeftKey(profile, epoch)
    val portNote = portLeftKey(profile, epoch)
    val addressLeft = left[addressNote]
    val portLeft = left[portNote]
    val passwordKey = passwordDraftKey(profile, epoch)
    val linkKey = linkDraftKey(profile, epoch)
    val passwordDraft = SecretDrafts.typed(passwordKey)
    val passwordBase = SecretDrafts.typed(draftBaseKey(passwordKey))
    val linkDraft = SecretDrafts.typed(linkKey)
    val linkBase = SecretDrafts.typed(draftBaseKey(linkKey))
    // A start or a reconnect was refused for what the form holds: from then on what it lacks is said ([required], kept
    // with the form). A pick's refusal — a tap in a list, «Сменить» here — is the shell's to keep ([validationPick]):
    // it marks the form while the profile is still not the connection, and is over with the pick that is made,
    // whichever screen makes it (FormRefusal.pickIsOver)
    var required by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(validationRequest, validationPick) { if (validationRequest > 0 && !validationPick) required = true }
    val pickHeld = validationRequest != 0 && validationPick && shownIsNotConnection(profile, connectionIndex)

    val linkMode = auth.csqttLinkMode
    // a draft that left with its screen, written then, is not shown when the screen is back (draftLeft)
    val address = addressDraft?.takeUnless { draftLeft(it, addressLeft) } ?: peer
    val portText = portDraft?.takeUnless { draftLeft(it, portLeft) } ?: port.toString()
    val password = passwordDraft ?: auth.connectionPassword
    val linkText = linkDraft ?: auth.csqttLink
    val shownLink = remember(linkText) { parseCsqttLink(linkText) }
    val storedLink = remember(auth.csqttLink) { parseCsqttLink(auth.csqttLink) }

    val results = remember(resultsJson) { VkHashValidationCodec.decode(resultsJson) }
    val own = remember(hashesRaw) { storedHashes(hashesRaw) }
    val ownCount = remember(own, results) { VkHashValidationCodec.active(own, results).size }
    val ownerHashes = if (linkMode) ReceivedHashes.ownerSet(storedLink?.serverSet.orEmpty(), received) else emptyList()
    val access = savedAccess
    val vkTokenActive = token.isNotBlank()
    // what a run of the profile connects through, read as the switch reads it — and as the check before a start, a
    // reconnect and a pick does: a refusal of theirs for the hashes always has its mark here (SourceCalls)
    val calls = remember(linkMode, storedLink, received, removedOwner, hashesRaw, results) {
        if (linkMode) {
            SourceCalls.ofLink(storedLink?.serverSet.orEmpty(), received, removedOwner, hashesRaw, results)
        } else {
            SourceCalls.ofOwn(hashesRaw, results)
        }
    }
    val hashesReady = calls.ready(savedAccess, storedToken = vkTokenActive, identity = identity, provider = provider, dionUsable = dionUsable)
    val issues = tunnelIssues(
        linkMode = linkMode, address = address, port = portText, password = password, link = linkText,
        linkValid = shownLink != null, hashesReady = hashesReady, required = required || pickHeld,
    )
    val view = TunnelView(
        profile = profile, epoch = epoch, store = store, linkMode = linkMode, access = access,
        vkTokenActive = vkTokenActive, vkUserId = vkUserId, accountsListed = accounts.isNotEmpty(), ownerHashes = ownerHashes,
        removedOwner = removedOwner, ownCount = ownCount,
        // «Потоки на ссылку»'s total: the VK links the account joins, never the guests' VK Teams links (the review's F9)
        startHashes = hashesAStartUses(ownerHashes.filterNot { it in removedOwner } + own, results).count(CallLinks::isVk), results = results,
        vkLinks = hashesAStartUses(ownerHashes.filterNot { it in removedOwner } + own, emptyMap()).count(CallLinks::isVk),
        running = running, run = run,
        issues = issues,
        linkCalls = storedLink?.calls,
        identity = identity,
        serverWay = serverWay,
        teamsHeld = calls.teamsHeld,
        provider = provider,
        serverProv = serverProv.first,
        provPicked = serverProv.second,
        fixed = fixed,
        dionHeld = calls.dionHeld,
        dionAccounts = dionAccounts,
        dionSelected = dionSelected,
        dionUsable = dionUsable,
    )

    // the password is typed inside the kit's field: the value it was typed over is noted once it has a draft
    if (passwordDraft != null && passwordBase == null) SideEffect { SecretDrafts.type(draftBaseKey(passwordKey), auth.connectionPassword) }
    // a draft goes once it no longer stands ([draftStands]): the store holds what it says — it was written when the
    // field was left — or holds what another screen put there since (a deploy's end writes the server it installed, a
    // link is taken by QR). And it goes when it left with its screen ([draftLeft]): written then, it is not the field's
    // any more, whatever the store holds by now. From then on the field follows the store again
    LaunchedEffect(addressDraft, addressBase, peer, addressLeft) {
        if (addressDraft != null && (draftLeft(addressDraft, addressLeft) || !draftStands(addressDraft, addressBase, peer))) {
            addressDraft = null
            addressBase = null
        }
        if (addressDraft == null && addressLeft != null) left.remove(addressNote)
    }
    LaunchedEffect(portDraft, portBase, port, portLeft) {
        val typed = portDraft
        if (typed != null && (draftLeft(typed, portLeft) || !draftStands(typed.toIntOrNull() ?: NO_PORT, portBase, port))) {
            portDraft = null
            portBase = null
        }
        if (portDraft == null && portLeft != null) left.remove(portNote)
    }
    LaunchedEffect(passwordDraft, passwordBase, auth.connectionPassword) {
        if (passwordDraft != null && !draftStands(passwordDraft, passwordBase, auth.connectionPassword)) SecretDrafts.clear(passwordKey)
    }
    LaunchedEffect(linkDraft, linkBase, auth.csqttLink) {
        if (linkDraft != null && !draftStands(linkDraft, linkBase, auth.csqttLink)) SecretDrafts.clear(linkKey)
    }

    val modeAction = profileModeAction(emptyMode, field = if (linkMode) linkText else address)
    val entry = entries.firstOrNull { it.index == profile }
    val connection = entries.firstOrNull { it.index == connectionIndex }?.takeIf { shownIsNotConnection(profile, connectionIndex) }
    val context = LocalContext.current.applicationContext
    val shell = LocalStore.current
    val owners = LocalOwners.current

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.tab_tunnel), style = Type.title, color = Csq.colors.text,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp).semantics { heading() },
            )
            if (entry != null) ShownProfile(entry, connection, onTunnel = true)
            // What was refused for what the form holds: a reconnect, under a running tunnel on this profile; a pick —
            // «Сменить», or a tap in a list — while the profile is still not the connection; else a start. One line,
            // over the form (the verify's N4)
            if ((required || pickHeld) && issues.any) {
                InvalidBanner(
                    when (FormRefusal.line(view.runsHere, pickHeld)) {
                        RefusalLine.Reconnect -> R.string.tunnel_reconnect_refused
                        RefusalLine.Pick -> R.string.tunnel_pick_refused
                        RefusalLine.Start -> R.string.tunnel_invalid_banner
                    },
                )
            }
            if (linkMode) {
                if (shownLink != null) LinkNoteCard(view)
                LinkCard(
                    view = view, linkText = linkText, storedLink = auth.csqttLink, shown = shownLink, modeAction = modeAction,
                    onLinkChange = {
                        if (SecretDrafts.typed(linkKey) == null) SecretDrafts.type(draftBaseKey(linkKey), auth.csqttLink)
                        SecretDrafts.type(linkKey, it.filterNot(Char::isWhitespace))
                    },
                )
            } else {
                OwnCard(
                    view = view, address = address, port = portText, storedPassword = auth.connectionPassword, modeAction = modeAction,
                    // an edit is typed over what the field shows — the stored value, also where a draft that left
                    // with its screen is still on its way out — and is a new draft: no write was issued for it
                    onAddress = {
                        if (addressDraft == null || draftLeft(addressDraft, addressLeft)) addressBase = peer
                        addressDraft = it.filterNot(Char::isWhitespace)
                        left.remove(addressNote)
                    },
                    onPort = {
                        if (portDraft == null || draftLeft(portDraft, portLeft)) portBase = port
                        portDraft = it.filter(Char::isDigit).take(5)
                        left.remove(portNote)
                    },
                    // a commit writes only a draft that still stands, and writes it once: one the store already holds,
                    // one typed over a value the store no longer holds and one that left with its screen before are
                    // dropped, and nothing is written. When it is the screen that goes ([leaving]) the draft is noted
                    // as it stands, written or dropped: it is dealt with, and the copy of it in the tab's saved state
                    // does not come back with the screen
                    commitAddress = { leaving ->
                        val text = addressDraft
                        when {
                            text == null -> Unit
                            draftLeft(text, left[addressNote]) || !draftStands(text, addressBase, peer) -> {
                                if (leaving) left[addressNote] = text
                                addressDraft = null
                                addressBase = null
                            }
                            else -> {
                                // «203.0.113.5:46000» is the two it holds, each in its own field
                                val apart = splitHostPort(text)
                                if (leaving) {
                                    left[addressNote] = text
                                    // the port it brings is the port from now on: a draft of the port field goes with it
                                    if (apart != null) portDraft?.let { left[portNote] = it }
                                } else if (apart != null) {
                                    addressDraft = apart.first
                                    portDraft = null
                                    portBase = null
                                }
                                drafts.write(TunnelManager.scope) { store.saveFormAddress(apart?.first ?: text, apart?.second, epoch) }
                            }
                        }
                    },
                    commitPort = { leaving ->
                        val text = portDraft
                        val typed = text?.toIntOrNull()
                        when {
                            text == null -> Unit
                            // an emptied field left as it is means "as it was"
                            text.isEmpty() || draftLeft(text, left[portNote]) ||
                                !draftStands(typed ?: NO_PORT, portBase, port) -> {
                                if (leaving) left[portNote] = text
                                portDraft = null
                                portBase = null
                            }
                            typed != null && typed in 1..65535 -> {
                                if (leaving) left[portNote] = text
                                drafts.write(TunnelManager.scope) { store.saveFormPort(typed, epoch) }
                            }
                        }
                    },
                )
            }
            MoreCard(view, open = moreOpen, onOpen = onMoreOpen)
        }
    }
}

/**
 * Runs [commit] when the field this is on is left: its focus lost, the app left, or the screen gone. A field of the
 * tunnel form is stored then and not while it is typed: a half-typed address or password in the store is what a running
 * tunnel's next restart would connect with. On the app's scope, so the last field typed before a tab change is stored.
 * [commit] is told whether it is the screen that goes (the app left, the tab or the screen gone) and not the focus
 * alone: a draft written then is written for good, and is not the field's when the screen is back ([draftLeft]).
 *
 * And when the app asks for it ([HoldDraft]): «Переподключить» reads the store, and a field can still be focused then —
 * the keyboard put away, the bar tapped. The store write itself goes through [Drafts.write], so the asker can wait for
 * it.
 */
@Composable
internal fun Modifier.commitWhenLeft(commit: (leaving: Boolean) -> Unit): Modifier {
    val run by rememberUpdatedState(commit)
    HoldDraft { run(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) run(true) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            run(true)
        }
    }
    return onFocusChanged { if (!it.hasFocus) run(false) }
}

/**
 * While this is composed, [commit] is what stores its holder's draft when the app asks every holder to
 * ([Drafts.storeAll]): a field that commits when left, a sheet that stores when closed. [commit] writes through
 * [Drafts.write].
 */
@Composable
internal fun HoldDraft(commit: () -> Unit) {
    val drafts = LocalOwners.current.drafts
    val now by rememberUpdatedState(commit)
    DisposableEffect(drafts) {
        val key = Any()
        drafts.hold(key) { now() }
        onDispose { drafts.release(key) }
    }
}

/**
 * Whether «Туннель» shows a profile that is not the connection (card p3-list-notes): then its top row says which one the
 * connection is. Not before the store has said who the connection is ([connection] null).
 */
internal fun shownIsNotConnection(shown: Int, connection: Int?): Boolean = connection != null && connection != shown

/**
 * [ProfileContext] for the profile [entry] a tab shows — «Туннель», and «Маршруты», which shows the same one (plan §0 item
 * 21) — with «Сменить» making it the connection.
 */
@Composable
internal fun ShownProfile(entry: ProfileEntry, connection: ProfileEntry?, onTunnel: Boolean) {
    val context = LocalContext.current.applicationContext
    val shell = LocalStore.current
    val owners = LocalOwners.current
    val nav = LocalNav.current
    val profile = entry.index
    ProfileContext(entry, connection) {
        // on the app's scope: a reconnect asked for by the pick goes out whatever becomes of the screen
        TunnelManager.scope.launch(Dispatchers.Main) {
            // What a form holds and has not stored yet — a field still in focus — is part of what is asked: it is
            // stored first, so the check reads it, as «Переподключить» does (the verify's N2: a form whole on screen
            // was refused until its last field was left)
            owners.drafts.storeAll()
            // a refusal marks what the form lacks, as a list's does: the shell keeps it, and the pick that is made
            // ends it. From another tab it leads to «Туннель», where the form is (the review's F7 of card p3-b5a-routes)
            if (pickUnlessItEndsTheTunnel(context, shell, profile) != null) {
                if (onTunnel) owners.refusals.refuse(profile, RefusalKind.Pick) else showRefused(nav, owners, shell, profile, RefusalKind.Pick)
            }
        }
    }
}

/**
 * The profile the tab shows, and the way to another (the canvas, F-Tunnel, F-TunnelLook): its type as an icon, its name,
 * where it connects; a tap opens «Профили» to LOOK at another one — nothing is picked there (the operator, 2026-11-29:
 * «when changing connection in tunnel - don't reconnect me»). While the profile shown is not the connection, a second
 * line says which one is, [connection], and «Сменить» ([onPick]; «Выбрать» until 2026-11-29) makes this one the
 * connection: a pick, as a tap on «Главная» is — refused only when it would move a tunnel that is on onto a profile the
 * start check refuses (pickUnlessItEndsTheTunnel).
 */
@Composable
private fun ProfileContext(entry: ProfileEntry, connection: ProfileEntry?, onPick: () -> Unit) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val host = remember(entry.link) { parseCsqttLink(entry.link)?.host.orEmpty() }
    // where it connects; the type is the icon's to say (the operator, 2026-11-29: «just icon instead of text»)
    val line = when (entry.kind) {
        ProfileKind.OwnServer -> entry.peer.ifEmpty { stringResource(R.string.tunnel_ctx_own_empty) }
        ProfileKind.Link -> host.ifEmpty { stringResource(R.string.profile_link_missing) }
        ProfileKind.Subscription -> entry.subscriptionTitle.ifEmpty { stringResource(R.string.profile_subscription) }
    }
    val description = stringResource(R.string.tunnel_ctx_description, entry.name)
    Column(Modifier.fillMaxWidth().clip(Shape.context).background(colors.surface).border(1.dp, colors.line, Shape.context)) {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
                .clickable(role = Role.Button, onClickLabel = description) { nav.open(Routes.profiles(look = true)) }
                .padding(start = 14.dp, top = 10.dp, end = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // TalkBack hears the type in words
            Icon(profileKindIcon(entry.kind), contentDescription = stringResource(profileKindName(entry.kind)), modifier = Modifier.size(22.dp), tint = colors.muted)
            Column(Modifier.weight(1f)) {
                Text(entry.name, style = Type.bodyStrong, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(line, style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.chevrons, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
        }
        if (connection != null) {
            Hairline()
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 40.dp).padding(start = 14.dp, end = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.home_picked, connection.name), style = Type.sub, color = colors.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                TextBtn(stringResource(R.string.tunnel_switch), onPick)
            }
        }
    }
}

/** Said over the form once a start, a reconnect or a pick was refused for what it holds (the canvas, F-TunnelInvalid, F-TunnelPickRefused). */
@Composable
private fun InvalidBanner(@StringRes text: Int) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().clip(Shape.card).background(colors.dangerSoft).padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.alert, contentDescription = null, modifier = Modifier.size(22.dp), tint = colors.danger)
        Text(stringResource(text), style = Type.fact, color = colors.text)
    }
}

/** The user's own server: where it is, the password its panel shows, and the hashes of the calls it is reached through. */
@Composable
private fun OwnCard(
    view: TunnelView,
    address: String,
    port: String,
    storedPassword: String,
    modeAction: ProfileModeAction?,
    onAddress: (String) -> Unit,
    onPort: (String) -> Unit,
    commitAddress: (leaving: Boolean) -> Unit,
    commitPort: (leaving: Boolean) -> Unit,
) {
    val focus = LocalFocusManager.current
    val drafts = LocalOwners.current.drafts
    val kindLink = stringResource(R.string.now_kind_link)
    val key = passwordDraftKey(view.profile, view.epoch)
    val store = view.store
    val epoch = view.epoch
    val done = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false)
    Card {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(
                stringResource(R.string.tunnel_address), address, onAddress,
                modifier = Modifier.weight(1.7f).commitWhenLeft(commitAddress),
                placeholder = stringResource(R.string.tunnel_address_hint),
                error = when (view.issues.address) {
                    AddressIssue.Missing -> stringResource(R.string.tunnel_address_missing)
                    AddressIssue.HasPort -> stringResource(R.string.tunnel_address_has_port)
                    AddressIssue.Local -> stringResource(R.string.tunnel_address_local)
                    null -> null
                },
                keyboard = done.copy(keyboardType = KeyboardType.Uri), onDone = { focus.clearFocus() },
                // a run that is a link's has no address to say (a config import made the profile an own server's)
                now = view.now(RunKey.ADDRESS) { if (it.linkMode) kindLink else it.address },
            )
            Field(
                stringResource(R.string.tunnel_port), port, onPort,
                modifier = Modifier.weight(1f).commitWhenLeft(commitPort),
                placeholder = CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT.toString(),
                error = if (view.issues.port) stringResource(R.string.tunnel_port_wrong) else null,
                keyboard = done.copy(keyboardType = KeyboardType.Number), onDone = { focus.clearFocus() },
                now = view.now(RunKey.PORT) { it.port.toString() },
            )
        }
        SecretField(
            stringResource(R.string.tunnel_password), key, stored = storedPassword,
            modifier = Modifier.commitWhenLeft { leaving ->
                val typed = SecretDrafts.typed(key)
                when {
                    typed == null -> Unit
                    // an emptied field left as it is means "as it was": a stored password is never erased by a field.
                    // And a draft that no longer stands is dropped, not written (see the address)
                    typed.isEmpty() || !draftStands(typed, SecretDrafts.typed(draftBaseKey(key)), storedPassword) -> SecretDrafts.clear(key)
                    isValidTunnelPassword(typed) -> {
                        drafts.write(TunnelManager.scope) { store.saveFormPassword(typed, epoch) }
                        // written as its screen goes, the draft goes with it (see draftLeft): kept in memory, it stood
                        // again once the store was put back to the password it was typed over, and was written over it
                        if (leaving) SecretDrafts.clear(key)
                    }
                }
            },
            placeholder = stringResource(R.string.tunnel_password_hint),
            error = when (view.issues.password) {
                PasswordIssue.Missing -> stringResource(R.string.tunnel_password_missing)
                PasswordIssue.Rule -> stringResource(R.string.tunnel_password_rule)
                null -> null
            },
            onDone = { focus.clearFocus() },
            // the password holds no space: a pasted one's stray space or line end is dropped, as the address's is
            accept = { it.filterNot(Char::isWhitespace) },
            // a password is never shown: the tunnel is on the one before
            now = if (view.waits(RunKey.PASSWORD)) stringResource(R.string.now_password) else null,
        )
        Hairline()
        AccessControls(view)
        if (modeAction == ProfileModeAction.USE_LINK) ModeAction(view, R.string.tunnel_use_link, linkMode = true)
    }
}

/** A participant's profile: the link it connects by, what the link says, and the hashes it brings. */
@Composable
private fun LinkCard(
    view: TunnelView,
    linkText: String,
    storedLink: String,
    shown: CsqttLink?,
    modeAction: ProfileModeAction?,
    onLinkChange: (String) -> Unit,
) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val focus = LocalFocusManager.current
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val drafts = LocalOwners.current.drafts
    val store = view.store
    val profile = view.profile
    val epoch = view.epoch
    val key = linkDraftKey(profile, epoch)
    val commitLink = { leaving: Boolean ->
        val typed = SecretDrafts.typed(key)
        when {
            typed == null -> Unit
            // a draft that no longer stands — the link the profile already holds, pasted or typed again, among them —
            // is dropped and nothing is written: an import would put back the owner's hashes that were taken out and
            // drop the set the server sent
            !draftStands(typed, SecretDrafts.typed(draftBaseKey(key)), storedLink) -> SecretDrafts.clear(key)
            // M-72: a link is written whole or not at all; an emptied field clears it
            typed.isEmpty() || parseCsqttLink(typed) != null -> {
                drafts.write(TunnelManager.scope) { store.saveFormLink(typed, epoch) }
                // written as its screen goes, the draft goes with it (see the password)
                if (leaving) SecretDrafts.clear(key)
            }
        }
        Unit
    }
    Card {
        Field(
            stringResource(R.string.tunnel_link), linkText, onLinkChange,
            modifier = Modifier.commitWhenLeft(commitLink),
            placeholder = stringResource(R.string.tunnel_link_hint), mono = true,
            error = when (view.issues.link) {
                LinkIssue.Missing -> stringResource(R.string.tunnel_link_missing)
                LinkIssue.Invalid -> stringResource(R.string.tunnel_link_invalid)
                null -> null
            },
            keyboard = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
            onDone = { focus.clearFocus() },
            // a link holds the password: it is named, not shown; an own server's run has no link to name (a config
            // import made the profile a link's)
            now = when {
                !view.waits(RunKey.LINK) -> null
                view.run?.uses?.linkMode == false -> stringResource(R.string.now_kind_own)
                else -> stringResource(R.string.now_link)
            },
            trailing = {
                Row {
                    IconBtn(Icons.clipboard, stringResource(R.string.action_paste), {
                        // a paste is the whole link at once: stored there and then
                        val copied = copiedText(context)
                        if (parseCsqttLink(copied) == null) {
                            messages.show(context.getString(R.string.add_clipboard_empty))
                        } else {
                            if (SecretDrafts.typed(key) == null) SecretDrafts.type(draftBaseKey(key), storedLink)
                            SecretDrafts.type(key, copied)
                            commitLink(false)
                        }
                    }, small = true, tint = colors.muted)
                    IconBtn(Icons.qr, stringResource(R.string.tunnel_link_scan), { nav.open(Routes.qrScanner()) }, small = true, tint = colors.muted)
                }
            },
        )
        if (shown != null) {
            Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.tunnel_server), style = Type.fact, color = colors.muted, modifier = Modifier.weight(1f))
                Text("${shown.host}:${shown.port}", style = Type.mono, color = colors.text)
            }
        }
        // «Звонки VK» stands on every link's profile (card p3-vk-access)
        if (view.ownerHashes.isNotEmpty() || shown != null) {
            Hairline()
            AccessControls(view)
        }
        if (modeAction == ProfileModeAction.ENTER_SERVER) ModeAction(view, R.string.tunnel_enter_server, linkMode = false)
    }
}

/**
 * «Обновлены сервером в 12:40», and for another day «Обновлены сервером 25.11 12:40»: [at] is a time, or a date and a
 * time ([noticeTime]).
 */
internal fun receivedLine(at: String): Int = if (' ' in at) R.string.tunnel_hashes_received_on else R.string.tunnel_hashes_received_at

/** What a link is short of, said before the link itself (the canvas, F-TunnelLinkStates). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkNoteCard(view: TunnelView) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val note = linkNote(
        view.ownerHashes, view.removedOwner, view.results, view.access, ownHashes = view.ownCount > 0, identity = view.identity,
        held = view.held,
    ) ?: return
    val (title, chip, kind, text) = when (note) {
        LinkNote.NeedsHashes -> Quad(R.string.tunnel_note_need_title, R.string.tunnel_note_need_chip, ChipKind.Warn, R.string.tunnel_note_need)
        LinkNote.AllRemoved -> Quad(R.string.tunnel_note_removed_title, R.string.tunnel_note_need_chip, ChipKind.Warn, R.string.tunnel_note_removed)
        LinkNote.Outdated -> Quad(R.string.tunnel_note_old_title, R.string.tunnel_note_old_chip, ChipKind.Danger, R.string.tunnel_note_old)
    }
    Card(gap = 6.dp) {
        FlowRow(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(title), style = Type.bodyStrong, color = colors.text)
            Chip(stringResource(chip), kind = kind)
        }
        Text(stringResource(text), style = Type.sub, color = colors.text)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Btn(stringResource(R.string.tunnel_note_own_hashes), { nav.open(Routes.hashes(view.profile)) }, small = true)
            // «Войти в VK» signs in and changes no way (plan VK-ACCOUNT-ENTRY §3.1: it put the profile on «Через API»,
            // which is gone); with an account on the phone there is nothing to sign in to
            if ((note == LinkNote.NeedsHashes || note == LinkNote.AllRemoved) && !view.vkTokenActive) {
                Btn(stringResource(R.string.tunnel_note_sign_in), { openVkSignIn(nav, view.profile) }, kind = BtnKind.Tonal, small = true)
            }
        }
    }
}

private data class Quad(val title: Int, val chip: Int, val kind: ChipKind, val text: Int)

/**
 * «Звонки» (card p3-vk-account-entry; renamed by card p3-teams-guests, D8): the profile's way into VK's calls —
 * «Свой звонок» first, the default — with «Как на сервере» first in its list (D10, D18: the way the server names, which
 * the profile follows until the user picks another); and «Авторизация» (D4–D6): who enters, a VK Teams guest or the
 * phone's account. Under them what the pair works from ([AccountControls], [HashesControls]). How a captcha is solved
 * is a row of «Дополнительно» (card p3-captcha-more).
 */
@Composable
private fun AccessControls(view: TunnelView) {
    val nav = LocalNav.current
    val name = stringResource(R.string.tunnel_access)
    val identityName = stringResource(R.string.tunnel_identity)
    // «С сервера» is offered where the server hands its logins out (D8): a link that says so, an own server whose panel
    // says so; elsewhere it is shown off, with why (the operator, 2026-12-04: as drawn, out/participant.png)
    val offered = serverCallsOffered(view)
    val offReason = when {
        offered -> null
        view.linkMode -> stringResource(R.string.access_server_off_link)
        else -> stringResource(R.string.access_server_off_own)
    }
    // D18: «Как на сервере» (null here) first; while the user has not picked, the field reads it with the server's way
    // under it in grey
    val serverName = accessName(view.serverWay.way)
    SettingRow(name, onInfo = { nav.open(Routes.info(InfoTopic.ACCESS)) }) {
        Select<VkAccess?>(
            // the field says what runs: «Как на сервере» only while the way IS the server's and the user has not picked
            // (a profile from before the pair can hold another way, not yet marked as the user's)
            selected = if (view.fixed.set.calls != null || view.serverWay.picked || view.access != view.serverWay.way) view.access else null,
            enabled = view.fixed.set.calls == null || wayCannotStart(view.access, view.identity, view.held, view.vkTokenActive, view.fixed.stopped),
            // a fixed way that cannot start is changed for another: «Как на сервере» is the one it is on
            options = listOfNotNull<Pair<VkAccess?, String>>((null to stringResource(R.string.access_as_server)).takeIf { view.fixed.set.calls == null }) +
                VkAccess.entries.map { it to accessName(it) },
            onSelect = { requestAccess(view, it) },
            description = name,
            off = offReason?.let { mapOf<VkAccess?, String>(VkAccess.Server to it) }.orEmpty(),
            subs = mapOf<VkAccess?, String>(null to serverName),
        )
    }
    view.fixed.set.calls?.let { FixedLine(view.fixed.callsLeft, accessName(VkAccess.ofCalls(it))) }
    // the way the run is on, where the profile's is another by now
    view.now(RunKey.ACCESS) { it.access }?.takeIf { it != view.access }?.let { NowLine(accessName(it), end = true) }
    // card p3-dion-account (D43): under «Свой звонок» too
    if (view.access != VkAccess.Server) ProviderControls(view)
    // card p3-dion: a room and no VK link of any kind — the server's or one's own (the review's F10) — the phone is Dion's
    // guest whatever «Авторизация» says (D4)
    val dionOnly = view.access == VkAccess.Hashes && view.held.dionOnly
    SettingRow(identityName, onInfo = { nav.open(Routes.info(InfoTopic.IDENTITY)) }) {
        Select(
            selected = if (dionOnly) null else view.identity,
            options = if (dionOnly) listOf<Pair<VkIdentity?, String>>(null to stringResource(R.string.identity_guest_only))
                else VkIdentity.entries.map { it to identityName(it) },
            onSelect = { identity -> if (identity != null) TunnelManager.scope.launch { view.store.saveVkIdentity(identity) } },
            description = identityName,
            enabled = !dionOnly,
        )
    }
    view.now(RunKey.IDENTITY) { it.identity }?.takeIf { it != view.identity }?.let { NowLine(identityName(it), end = true) }
    // card p3-phone-2 (D1–D3): one line under the three fields — why a pick does not serve, or who enters Dion
    callsNote(
        view.access, view.provider, view.provPicked, view.identity, view.vkTokenActive, view.dionUsable, view.held,
        holdsLinks = view.ownCount > 0 || view.ownerInUse > 0,
    )?.let { note -> Text(stringResource(note.text()), style = Type.sub, color = if (note.warn) Csq.colors.warn else Csq.colors.muted) }
    // card p3-dion-account (§20.13 O4, O5): an own server's panel is read here whatever the way — the rows that name the
    // server's accounts, the lists' server sections and «С сервера»'s offer read it
    val ownServer = if (view.linkMode) false else rememberServerPanel(view)
    if (view.access == VkAccess.Server) {
        // the server's account makes the calls (D7); D6's run on the phone's own account says so
        Text(stringResource(R.string.tunnel_server_calls_line), style = Type.sub, color = Csq.colors.muted)
        val fallback by TunnelManager.serverFallbackOn.collectAsStateWithLifecycle()
        val why by TunnelManager.serverFallbackCode.collectAsStateWithLifecycle()
        if (fallback && view.runsHere) {
            Text(
                stringResource(if (why.isEmpty() || why == ServerCallsWord.UNREACHABLE) R.string.tunnel_server_fallback else R.string.tunnel_server_fallback_refused),
                style = Type.sub, color = Csq.colors.warn,
            )
        }
    }
    // the two account rows (§20.13 O2, D47): each names the account that does its provider's part of the run
    val rows = accountRows(view.access, ownServer, dionRowShown(view))
    if (rows.vk == Whose.Phone) AccountControls(view)
    if (rows.vk == Whose.Server) ServerVkRow(view)
    if (rows.dion == Whose.Phone) DionRow(view)
    if (rows.dion == Whose.Server) ServerDionRow(view)
    if (view.access == VkAccess.Hashes) HashesControls(view)
    // T6b (D14, card p3-teams-links): «По ссылкам» as a guest with no VK Teams link — said before any start
    if (view.access.guestCannotJoin(view.identity, view.held)) {
        Text(stringResource(R.string.tunnel_guest_no_links), style = Type.sub, color = Csq.colors.danger)
    }
}

/**
 * Under a row the owner set (card p3-controls-app): «Задано сервером»; where the user left it from the failure screen — a
 * way or a provider that does not answer from this network never strands them — what the owner set, by [name].
 */
@Composable
private fun FixedLine(left: Boolean, name: String) {
    LockedLine(text = if (left) stringResource(R.string.locked_by_server_as, name) else stringResource(R.string.locked_by_server))
}

/** [CallsNote]'s words (card p3-phone-2; the operator, 2026-12-16 «Shorter»: each one row). */
private fun CallsNote.text(): Int = when (this) {
    CallsNote.DionNoGuest -> R.string.calls_note_dion_no_guest
    CallsNote.DionNotSignedIn -> R.string.calls_note_dion_signed_out
    CallsNote.VkNotSignedIn -> R.string.calls_note_vk_signed_out
    CallsNote.DionGuest -> R.string.calls_note_dion_guest
    CallsNote.LinksUnused -> R.string.calls_note_links_unused
    CallsNote.LinksDionOnly -> R.string.calls_note_links_dion_only
    CallsNote.LinksNoDion -> R.string.calls_note_links_no_dion
}

/**
 * Card p3-dion-account (§20.6 P3): the phone's «Аккаунт Dion» row stands under «Свой звонок» where Dion can serve it — the
 * profile's «Провайдер» is Dion, or the phone holds a Dion account — and never under «Без входа», which uses no account.
 */
private fun dionRowShown(view: TunnelView): Boolean =
    view.access == VkAccess.Around && view.identity != VkIdentity.Guest && (view.provider == Provider.DION || view.dionAccounts.isNotEmpty())

/**
 * «Провайдер» (card p3-dion; the operator's D33, D36, D37 — `variants/dion/out/one-tunnel.png`): VK or Dion, «Как на
 * сервере» first with the server's under it in grey; the other provider is the reserve, said in the field's own second
 * line (D48) while the profile holds its links. Card p3-dion-account (D43, D48 — `variants/dion2/out/provider-d48.png`):
 * under «Свой звонок» too, its reserve [ownCall]'s; a pick that cannot serve the own call (Dion with no usable Dion
 * account, or under «Без входа»; VK under «Свой аккаунт» with no VK account) reads the provider that does serve it,
 * «Запасной: …», in orange.
 */
@Composable
private fun ProviderControls(view: TunnelView) {
    val nav = LocalNav.current
    val name = stringResource(R.string.tunnel_provider)
    val vk = stringResource(R.string.provider_vk)
    val dion = stringResource(R.string.provider_dion)
    fun nameOf(provider: String) = if (provider == Provider.DION) dion else vk
    val reserveVk = stringResource(R.string.provider_reserve, vk)
    val reserveDion = stringResource(R.string.provider_reserve, dion)
    val ownWay = view.access == VkAccess.Around
    // under «Свой звонок»: the run [main] would take — its own reserve, or, where it cannot serve, the one that does
    fun lineOf(main: String): OwnLine = ownProviderLine(main, view.identity, view.vkTokenActive, view.dionUsable)
    // the reserve a main provider has: its links held — for VK a link its «Авторизация» joins (the core's: the review's
    // F10), a room for Dion
    fun reserveOf(main: String): String? = when {
        ownWay -> lineOf(main).reserve?.let { if (it == Provider.DION) reserveDion else reserveVk }
        main == Provider.DION && view.held.vkHas(view.identity) -> reserveVk
        main == Provider.VK && view.dionHeld -> reserveDion
        else -> null
    }
    val serverName = nameOf(view.serverProv)
    val serverLine = reserveOf(view.serverProv)?.let { stringResource(R.string.provider_reserve_as_server, serverName, it.substringAfter(": ")) }
        ?: serverName
    SettingRow(name, onInfo = { nav.open(Routes.info(InfoTopic.PROVIDER)) }) {
        Select<String?>(
            selected = if (view.fixed.set.prov != null || view.provPicked) view.provider else null,
            enabled = view.fixed.set.prov == null,
            options = listOf<Pair<String?, String>>(null to stringResource(R.string.access_as_server), Provider.VK to vk, Provider.DION to dion),
            onSelect = { picked ->
                TunnelManager.scope.launch {
                    if (picked == null) view.store.followServerProvider() else view.store.saveProvider(picked)
                }
            },
            description = name,
            subs = buildMap {
                put(null, serverLine)
                reserveOf(Provider.VK)?.let { put(Provider.VK, it) }
                reserveOf(Provider.DION)?.let { put(Provider.DION, it) }
            },
            // the user's own pick only (D48): the server's choice under «Как на сервере» stays grey, D18 — a server set to
            // Dion colours no phone orange (§20.6 P3, §22 Round 7; the review's F3)
            // card p3-phone-2 (D2): «По ссылкам» by the same rule, from the links held
            warnSubs = if (ownWay) ownWarnChoices(view.identity, view.vkTokenActive, view.dionUsable) else linksWarnChoices(view.identity, view.held, view.vkTokenActive),
        )
    }
    view.fixed.set.prov?.let { FixedLine(view.fixed.provLeft, nameOf(it)) }
}

/**
 * Whether «С сервера» can be chosen for [view]'s profile (D8): a link that says `calls=server`; an own server whose panel
 * last said its «Звонки VK» is «С сервера»; and a profile on it already, so it can be left and taken back.
 */
@Composable
private fun serverCallsOffered(view: TunnelView): Boolean = com.csqtt.client.serverCallsOffered(
    view.access, view.linkMode, view.linkCalls, ServerAccounts.states[view.profile]?.status?.offersServerCalls == true,
)

/** The hashes a way by hashes connects through: a link's owner's set with the participant's own, or the profile's own alone. */
@Composable
private fun HashesControls(view: TunnelView) {
    val colors = Csq.colors
    val nav = LocalNav.current
    if (view.ownerHashes.isNotEmpty()) {
        // when the server last sent this profile its hashes; 0 until the store has answered, and when it never did
        val receivedAt by view.store.receivedHashesAt.collectAsStateWithLifecycle(initialValue = 0L)
        // the owner's hashes, never shown, with the participant's own beside them, in one sheet
        NavRow(
            stringResource(R.string.tunnel_owner_hashes),
            // T6c (D14, card p3-teams-links): the server's VK Teams links named beside its VK ones
            if (view.ownerTeamsInUse > 0) {
                stringResource(R.string.tunnel_owner_hashes_sub_teams, view.ownerTeamsInUse, view.ownerInUse - view.ownerTeamsInUse, view.ownCount)
            } else {
                stringResource(R.string.tunnel_owner_hashes_sub, view.ownerInUse, view.ownCount)
            },
            danger = view.issues.hashes,
            now = view.hashesNow(),
        ) { nav.open(Routes.hashes(view.profile)) }
        // The server's hashes are always taken (the operator, 2026-11-29: «Always on, no switch»): there is nothing
        // to set, so one line says when it last sent them — and nothing before it ever did
        if (receivedAt > 0L) {
            val at = remember(receivedAt) { noticeTime(receivedAt) }
            Text(stringResource(receivedLine(at), at), style = Type.sub, color = colors.muted)
        }
        Text(stringResource(R.string.tunnel_accept_hint), style = Type.sub, color = colors.muted)
    } else {
        Btn(
            if (view.ownCount > 0) stringResource(R.string.tunnel_hashes_button, view.ownCount)
            else stringResource(R.string.tunnel_hashes_add),
            { nav.open(Routes.hashes(view.profile)) },
            modifier = Modifier.fillMaxWidth(), icon = Icons.link, kind = if (view.issues.hashes) BtnKind.Danger else BtnKind.Plain,
        )
        if (view.issues.hashes) Text(stringResource(R.string.tunnel_hashes_missing), style = Type.sub, color = colors.danger)
        view.hashesNow()?.let { NowLine(it) }
    }
}

/**
 * The VK account both ways enter calls with: the phone's one, for every connection (card p3-vk-phone-account). While
 * the phone holds none, the sign-in is one tap, right here (the canvas, F-TunnelAccessSignIn; the operator, 2026-11-29:
 * «"Войти в VK" button»), and «Токен» beside it opens «Токен VK», the token's field alone; one line under them says why
 * (plan VK-ACCOUNT-ENTRY §3.4). With any account on the phone, the row: it names the selected one and leads to the list —
 * or, with none selected (VK refused the one that was, or it was deleted), says in red to choose one
 * (F-TunnelAccountChoose).
 */
@Composable
private fun AccountControls(view: TunnelView) {
    val colors = Csq.colors
    val nav = LocalNav.current
    // card p3-teams-guests: what the pair does with the account (VkAccess.accountNeed) — nothing for a guest (T4, T6);
    // «Авто»'s reserve with the sign-in secondary and its line (T1, D12) or the account named as the reserve (T3); the
    // account itself as before (T5)
    // «Потоки на ссылку»'s count of VK links (the review's F9) is the VK links the account could join
    val need = view.access.accountNeed(view.identity, view.held)
    if (need == AccountNeed.None) return
    val reserve = need == AccountNeed.Reserve
    if (!view.accountsListed) {
        // the other way to an account, a token of one: «Токен» beside the sign-in, on the same line (the operator,
        // 2026-12-01, after the rendered variants: «Paste icon + Токен»), opens its field alone (the operator, the
        // same day: «If I click on token - only display token»); TalkBack names what it does
        val paste = stringResource(R.string.tunnel_paste_token)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(
                stringResource(R.string.tunnel_note_sign_in), { openVkSignIn(nav, view.profile) },
                modifier = Modifier.weight(1f), icon = Icons.user, kind = if (reserve) BtnKind.Tonal else BtnKind.Primary,
            )
            Btn(
                stringResource(R.string.tunnel_token), { nav.open(Routes.vkToken(view.profile)) },
                modifier = Modifier.semantics { contentDescription = paste }, icon = Icons.clipboard, kind = BtnKind.Tonal,
            )
        }
        // a sign-in refused because a server of this phone holds the account (Q26) says so here, in its place
        val refused = PhoneAccountRefusal.line
        Text(
            refused ?: stringResource(
                if (reserve) R.string.tunnel_account_reserve else R.string.tunnel_account_needed,
            ),
            style = Type.sub,
            color = if ((view.issues.hashes && !reserve) || refused != null) colors.danger else colors.muted,
        )
    } else {
        NavRow(
            stringResource(R.string.tunnel_account),
            when {
                !view.vkTokenActive -> stringResource(R.string.tunnel_account_choose)
                reserve && view.vkUserId.isNotEmpty() -> stringResource(R.string.tunnel_account_reserve_on, view.vkUserId)
                reserve -> stringResource(R.string.tunnel_account_reserve_on_plain)
                view.vkUserId.isNotEmpty() -> stringResource(R.string.tunnel_account_on, view.vkUserId)
                else -> stringResource(R.string.tunnel_account_on_plain)
            },
            danger = !view.vkTokenActive && !reserve,
            // the account is the phone's: a tunnel on any profile is the one another account waits for
            now = LocalRun.current?.takeIf { RunKey.ACCOUNT in it.keys }?.let { runAccountName(it.uses) },
        ) { nav.open(Routes.vkAccounts(view.profile)) }
    }
}

/**
 * A way is stored at once: the risk is asked about at the first VK sign-in, not at a switch (the operator, 2026-12-03).
 * A way picked holds as the user's (D10); «Как на сервере» ([access] null) follows the server's again.
 */
private fun requestAccess(view: TunnelView, access: VkAccess?) {
    TunnelManager.scope.launch { if (access == null) view.store.followServerWay() else view.store.saveVkAccess(access) }
}

/** The empty profile's one way to the other kind: a text action under the field it is the alternative to. */
@Composable
private fun ModeAction(view: TunnelView, text: Int, linkMode: Boolean) {
    // the store checks again that the profile is still empty
    TextBtn(stringResource(text), { TunnelManager.scope.launch { view.store.switchEmptyProfileMode(linkMode) } })
}

@Composable
internal fun Hairline() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Csq.colors.lineSoft))
}

/**
 * A row that leads on: what it opens, a line about it, a chevron. [danger] marks what a refused start asked for. [now]:
 * what the running tunnel uses of what the row leads to, where that is not what the row says.
 */
@Composable
internal fun NavRow(title: String, sub: String?, danger: Boolean = false, now: String? = null, onClick: () -> Unit) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.body, color = colors.text)
            if (sub != null) Text(sub, style = Type.sub, color = if (danger) colors.danger else colors.muted)
            if (now != null) NowLine(now)
        }
        Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
    }
}

/** «Авторизация»'s choice, as its list and its «?» name it (card p3-teams-guests). */
@Composable
internal fun identityName(identity: VkIdentity): String = stringResource(
    when (identity) {
        VkIdentity.Auto -> R.string.identity_auto
        VkIdentity.Guest -> R.string.identity_guest
        VkIdentity.Account -> R.string.identity_account
    },
)

/** A way's name, as «Звонки» lists it and its «?» begins its paragraph. */
@Composable
internal fun accessName(access: VkAccess): String = stringResource(
    when (access) {
        VkAccess.Around -> R.string.access_around
        VkAccess.Hashes -> R.string.access_hashes
        VkAccess.Server -> R.string.access_server
    },
)

/**
 * The VK account the run is on, for «Сейчас: …»: its VK id when it has one. A token pasted with no id names none —
 * its key in the phone's list is the list's own and is never shown (the review's F1 of p3-vk-phone-account) — nor
 * does an account the list no longer holds: «прежний аккаунт»; a pool can serve with no account at all.
 */
@Composable
internal fun runAccountName(uses: RunUses): String {
    val id = VkAccounts.userId(uses.accountId)
    return when {
        !uses.hasAccount -> stringResource(R.string.now_account_none)
        id.isEmpty() -> stringResource(R.string.now_account_old)
        else -> stringResource(R.string.now_account_id, id)
    }
}

/** «Сейчас: прежние хеши», where the profile's own hashes or the owner's taken out are not the ones the run started with. */
@Composable
private fun TunnelView.hashesNow(): String? =
    if (waits(RunKey.OWN_HASHES) || waits(RunKey.OWNER_HASHES)) stringResource(R.string.now_hashes) else null

/**
 * Opens the VK sign-in for [profile]; the last session's cookies go first, so that the sign-in can be to another
 * account (the account just signed in to keeps its own cookies in the phone's list). With the tunnel on too: a run
 * enters its calls with the account it started with (card p3-vk-run-account), and the one signed in to is stored for
 * the next connection. The first sign-in of the app is asked about first (VkSignInDialog).
 */
internal fun openVkSignIn(nav: NavModel, profile: Int) {
    com.csqtt.client.VkAuthWebViewManager.clearVkSessionCookies { nav.open(Routes.vkSignIn(profile)) }
}
