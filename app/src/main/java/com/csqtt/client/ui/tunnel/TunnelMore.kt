package com.csqtt.client.ui.tunnel

import com.csqtt.client.PerHashStreams
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.layout.Layout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CallLinks
import com.csqtt.client.CaptchaChoice
import com.csqtt.client.CsqttConstants
import com.csqtt.client.DpiSplitMode
import com.csqtt.client.R
import com.csqtt.client.RunKey
import com.csqtt.client.StreamZone
import com.csqtt.client.StreamsLine
import com.csqtt.client.StreamsPlan
import com.csqtt.client.StreamsSlider
import com.csqtt.client.TunnelManager
import com.csqtt.client.TurnSubnetRegistry
import com.csqtt.client.Held
import com.csqtt.client.OwnerStreams
import com.csqtt.client.VkAccess
import com.csqtt.client.VkIdentity
import com.csqtt.client.VpnMtu
import com.csqtt.client.WorkerCountPolicy
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.LockedLine
import com.csqtt.client.ui.components.NowLine
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Select
import com.csqtt.client.ui.components.SettingRow
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.dynamicInk
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.launch

private const val MTU_CUSTOM = "custom"
private val Fingerprints = CsqttConstants.Tunnel.FINGERPRINTS.map { it to it.replaceFirstChar(Char::uppercaseChar) }
private val Inset = RoundedCornerShape(14.dp)

/**
 * «Дополнительно» (the canvas, F-TunnelMore, F-TunnelMoreTcp, F-TunnelMoreCaptcha): how the tunnel is made — SRTP, the
 * transport, the streams, the MTU, the fingerprint, how a captcha is solved. The way to VK is not here: «Звонки VK»
 * stands in the profile's card (card p3-vk-access). Folded until asked for; open, it stays open on every
 * profile. Nothing is held while the tunnel runs (the operator, 2026-11-27). All but one of the rows are read when a run
 * starts, so a change is for the next connection: the row then says what the tunnel uses now, under its choice, and the
 * bar over the tabs offers the reconnect (card p3-apply-bar; the operator, 2026-11-28). The MTU is the VPN
 * interface's, which is made again while the tunnel runs: it is changed at once, and says so.
 */
@Composable
internal fun MoreCard(view: TunnelView, open: Boolean, onOpen: (Boolean) -> Unit) {
    val colors = Csq.colors
    Card(gap = 2.dp) {
        val label = stringResource(if (open) R.string.tunnel_more_fold else R.string.tunnel_more_unfold)
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 28.dp)
                .clickable(role = Role.Button, onClickLabel = label) { onOpen(!open) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.tunnel_more), style = Type.cardTitle, color = colors.text,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            Icon(if (open) Icons.chevronUp else Icons.chevronDown, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
        }
        if (open) {
            More(view)
        } else {
            Text(
                stringResource(if (view.linkMode) R.string.tunnel_more_sub else R.string.tunnel_more_sub_owner),
                style = Type.sub, color = colors.muted,
            )
        }
    }
}

@Composable
private fun More(view: TunnelView) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val store = view.store
    val scope = TunnelManager.scope
    // null until the store has answered: a choice is drawn as stored, never as a default that the next frame corrects
    // (§4.2 rule 3)
    val storedTransport by store.turnTransport.collectAsStateWithLifecycle(initialValue = null)
    val storedDpi by store.dpiSplit.collectAsStateWithLifecycle(initialValue = null)
    val storedSrtp by store.srtpMode.collectAsStateWithLifecycle(initialValue = null)
    val storedFingerprint by store.selectedFingerprint.collectAsStateWithLifecycle(initialValue = null)
    val storedSubnet by store.selectedTurnSubnet.collectAsStateWithLifecycle(initialValue = null)
    val storedLimit by store.turnSubnetIpLimit.collectAsStateWithLifecycle(initialValue = null)
    val storedCaptcha by store.captchaMode.collectAsStateWithLifecycle(initialValue = null)
    val storedCaptchaPath by store.captchaWbvSolveMethod.collectAsStateWithLifecycle(initialValue = null)
    val transport = storedTransport ?: return
    val dpi = storedDpi ?: return
    val srtp = storedSrtp ?: return
    val fingerprint = storedFingerprint ?: return
    val subnet = storedSubnet ?: return
    val ipLimit = storedLimit ?: return
    val captcha = CaptchaChoice.of(storedCaptcha ?: return)
    val captchaManual = (storedCaptchaPath ?: return) != "auto"

    SettingRow(stringResource(R.string.tunnel_srtp), onInfo = { nav.open(Routes.info(InfoTopic.SRTP)) }) {
        Select(
            selected = srtp,
            options = SrtpChoices.map { it.mode to srtpName(it.mode) },
            onSelect = { picked ->
                // WRAP-SRTP is asked about first and stored only on «Понятно» (RiskKind.SRTP_WRAP)
                if (picked == CsqttConstants.SrtpMode.WRAP && srtp != picked) {
                    nav.open(Routes.risk(view.profile, RiskKind.SRTP_WRAP, picked))
                } else {
                    scope.launch { store.saveSrtpMode(picked) }
                }
            },
            description = stringResource(R.string.tunnel_srtp),
        )
    }
    view.now(RunKey.SRTP) { it.srtp }?.let { NowLine(srtpName(it), end = true) }
    // and said for as long as it is chosen (the operator, 2026-12-05: «3. Both»)
    if (srtp == CsqttConstants.SrtpMode.WRAP) Text(stringResource(R.string.tunnel_srtp_wrap_says), style = Type.sub, color = colors.warn)

    SettingRow(stringResource(R.string.tunnel_transport), onInfo = { nav.open(Routes.info(InfoTopic.TRANSPORT)) }) {
        Select(
            selected = transport,
            options = listOf(CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT to UDP, CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS to TCP),
            onSelect = { picked -> scope.launch { store.saveTurnTransport(picked) } },
            description = stringResource(R.string.tunnel_transport),
        )
    }
    view.now(RunKey.TRANSPORT) { it.transport }?.let { NowLine(if (DpiSplitMode.isAvailable(it)) TCP else UDP, end = true) }
    if (DpiSplitMode.isAvailable(transport)) {
        Column(
            Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp).background(colors.raised, Inset).padding(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.tunnel_dpi), style = Type.label, color = colors.muted)
            Seg(DpiSplitMode.entries.map { stringResource(it.text()) }, DpiSplitMode.entries.indexOf(dpi), { index ->
                scope.launch { store.saveDpiSplit(DpiSplitMode.entries[index]) }
            })
            // the level the run splits with — none while it is on UDP
            view.now(RunKey.DPI) { it.dpi }?.let { NowLine(stringResource(it.text())) }
            // what the picked level does, and what it costs: the levels' names alone say neither
            Text(stringResource(dpi.says()), style = Type.sub, color = colors.muted)
        }
    }

    // «Потоки на хеш» in «По хешам», the total in «Свой звонок» (plan VK-ACCOUNT-ENTRY §3.6)
    // card p3-teams-links (D23): a «По ссылкам» run as a guest in VK Teams links has «Потоки», the account's «Потоки на ссылку»
    val perLink = view.access == VkAccess.Hashes && !view.access.teamsRun(view.identity, view.held)
    if (view.fixed.set.streams != null) OwnerStreamsRow(view, perLink)
    else if (perLink) StreamsPerHash(view) else Streams(view)
    Mtu(view)

    SettingRow(stringResource(R.string.tunnel_fingerprint)) {
        Select(fingerprint, Fingerprints, { scope.launch { store.saveFingerprint(it) } }, stringResource(R.string.tunnel_fingerprint))
    }
    view.now(RunKey.FINGERPRINT) { it.fingerprint }?.let { used -> NowLine(Fingerprints.firstOrNull { it.first == used }?.second ?: used, end = true) }
    Captcha(view, captcha, captchaManual)
    // which of VK's servers carry the tunnel is the choice of whoever runs the server
    if (!view.linkMode) {
        NavRow(
            stringResource(R.string.tunnel_turn),
            turnName(subnet, ipLimit),
            now = view.now(RunKey.TURN) { it }?.let { turnName(it.turnSubnet, it.turnLimit) },
        ) { nav.open(Routes.turnSubnets(view.profile)) }
    }
}

/** A choice of TURN subnets in words: all of VK's, or one subnet and how many of its addresses. */
@Composable
private fun turnName(subnet: String, ipLimit: String): String {
    val title = TurnSubnetRegistry.getSubnet(subnet)?.title
    return when {
        title == null -> stringResource(R.string.tunnel_turn_all)
        ipLimit.toIntOrNull() == null -> stringResource(R.string.tunnel_turn_all_ips, title)
        else -> stringResource(R.string.tunnel_turn_ips, title, ipLimit)
    }
}

/**
 * «Режим SRTP»'s choices in ONE order, for the row's list and for what «?» says alike (the operator, 2026-11-29): DTLS
 * first, the default, then WRAP. «Авто» is gone (D10, card p3-dtls-password-binding; the operator, 2026-12-05: «rename
 * auto to dtls»): DTLS no longer falls back to WRAP, and a profile that stored «Авто» reads DTLS. [name]: what the mode
 * is called in every language. [info]: its paragraph under «?».
 */
internal class SrtpChoice(val mode: String, val name: String, val info: Int)

internal val SrtpChoices = listOf(
    SrtpChoice(CsqttConstants.SrtpMode.DTLS, "DTLS-SRTP", R.string.info_srtp_dtls),
    SrtpChoice(CsqttConstants.SrtpMode.WRAP, "WRAP-SRTP", R.string.info_srtp_wrap),
)

/** A mode as the list names it; anything but WRAP (an older run's «auto» included) is DTLS. */
private fun srtpName(mode: String): String =
    (SrtpChoices.firstOrNull { it.mode == mode } ?: SrtpChoices.first()).name

private fun DpiSplitMode.says(): Int = when (this) {
    DpiSplitMode.OFF -> R.string.tunnel_dpi_off_says
    DpiSplitMode.LIGHT -> R.string.tunnel_dpi_light_says
    DpiSplitMode.MEDIUM -> R.string.tunnel_dpi_medium_says
    DpiSplitMode.HEAVY -> R.string.tunnel_dpi_heavy_says
}

private fun DpiSplitMode.text(): Int = when (this) {
    DpiSplitMode.OFF -> R.string.tunnel_dpi_off
    DpiSplitMode.LIGHT -> R.string.tunnel_dpi_light
    DpiSplitMode.MEDIUM -> R.string.tunnel_dpi_medium
    DpiSplitMode.HEAVY -> R.string.tunnel_dpi_heavy
}

// what these are called everywhere, in every language
private const val UDP = "UDP"
private const val TCP = "TCP"
private const val WBV = "WBV"
private const val RJS = "RJS"

/**
 * «Капча» (the canvas, F-TunnelMore, F-TunnelMoreCaptcha; card p3-captcha-more, the operator, 2026-12-01: «the capcha
 * goes into "dopolnitelno" and will have 3 options: auto, rjs and wbv. if wbv is selected - one more option - auto or
 * manual»): how a captcha VK asks a stream for is solved, on every way of «Звонки VK» — each can come to the entry
 * that asks for one. With «WBV» the next row, drawn as this one is: «Путь обхода», by the browser itself or by the
 * user. A run reads both when it starts: under each, what the tunnel uses now where that is another.
 */
@Composable
private fun Captcha(view: TunnelView, choice: CaptchaChoice, manual: Boolean) {
    val nav = LocalNav.current
    val store = view.store
    val scope = TunnelManager.scope
    val name = stringResource(R.string.tunnel_captcha)
    SettingRow(name, onInfo = { nav.open(Routes.info(InfoTopic.CAPTCHA)) }) {
        Select(choice, CaptchaChoice.entries.map { it to captchaName(it) }, { scope.launch { store.saveCaptchaChoice(it) } }, name)
    }
    view.now(RunKey.CAPTCHA_MODE) { CaptchaChoice.of(it.captchaMode) }?.takeIf { it != choice }?.let { NowLine(captchaName(it), end = true) }
    if (choice != CaptchaChoice.Wbv) return
    val path = stringResource(R.string.tunnel_captcha_path)
    SettingRow(path) {
        Select(
            selected = manual,
            options = listOf(false to stringResource(R.string.tunnel_work_auto), true to stringResource(R.string.tunnel_captcha_manual)),
            onSelect = { scope.launch { store.saveWbvCaptchaSolveMethod(if (it) "manual" else "auto") } },
            description = path,
        )
    }
    // only «WBV» has a path: a run on another choice is said by the row above, and has none to say here
    view.now(RunKey.CAPTCHA_SOLVE) { it }?.takeIf { CaptchaChoice.of(it.captchaMode) == CaptchaChoice.Wbv }?.let { used ->
        val usedManual = used.captchaSolve != "auto"
        if (usedManual != manual) NowLine(stringResource(if (usedManual) R.string.tunnel_captcha_manual else R.string.tunnel_work_auto), end = true)
    }
}

/** A choice of «Капча» as its list names it: «Авто», or what the method is called in every language. */
@Composable
private fun captchaName(choice: CaptchaChoice): String = when (choice) {
    CaptchaChoice.Auto -> stringResource(R.string.tunnel_work_auto)
    CaptchaChoice.Rjs -> RJS
    CaptchaChoice.Wbv -> WBV
}

/** How far a line under a track (the total of «Потоки на хеш») is drawn up towards its line: the track keeps 22 dp under its line for a finger. */
private val LineRise = 10.dp

/** A zone's colour, and the ground of a pill in it: as a chip of the same kind pairs them. */
@Composable
private fun StreamZone.colors(): Pair<Color, Color> {
    val colors = Csq.colors
    return when (this) {
        StreamZone.Green -> colors.ok to colors.okSoft
        StreamZone.Blue -> colors.accentText to colors.accentSoft
        StreamZone.Orange -> colors.warn to colors.warnSoft
        StreamZone.Red -> colors.danger to colors.dangerSoft
    }
}

/**
 * «Потоки» the server's owner set (card p3-controls-app; planning, 2026-12-23): a total, with no slider — the pill holds what a
 * run takes, which the way, the links or a subscription can make less than the owner's number.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OwnerStreamsRow(view: TunnelView, perLink: Boolean) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val allowed by view.store.ownerStreams.collectAsStateWithLifecycle(initialValue = null)
    val total = allowed ?: return
    val runs = when {
        WorkerCountPolicy.dynamic(total) -> total
        perLink -> OwnerStreams.onLinks(total, view.startHashes.coerceIn(1, CallLinks.PER_KIND))
        else -> OwnerStreams.capped(total, WorkerCountPolicy.maximum(true))
    }
    val name = stringResource(R.string.tunnel_streams)
    FlowRow(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = Type.body, color = colors.text)
            IconBtn(
                Icons.help, stringResource(R.string.setting_about, name),
                { nav.open(Routes.info(InfoTopic.STREAMS)) }, small = true, tint = colors.faint,
            )
        }
        Text(
            streamsWord(runs), style = Type.figure, color = colors.muted, softWrap = false,
            modifier = Modifier.background(colors.raised, Shape.pill).padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
    LockedLine(text = stringResource(R.string.locked_by_server))
}

/**
 * «Потоки» of «Свой звонок» (the operator, 2026-11-27; in tens since 2026-12-01; card p3-vk-account-entry: «По хешам»
 * has «Потоки на хеш», [StreamsPerHash]): the count the profile asks for, on the account's one call. The line has its
 * zones — green to 20, blue to 50, orange to 70 — and a thumb let go in the orange zone, from a zone below it, is asked
 * about before the count is stored; nothing caps a count below the way's 70. The server's limit, when the server named
 * one, is marked on the track (S10).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Streams(view: TunnelView) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val store = view.store
    val stored by store.workersPerHash.collectAsStateWithLifecycle(initialValue = null)
    val storedMaximum by store.workersMaximum.collectAsStateWithLifecycle(initialValue = null)
    val serverWorkers by TunnelManager.serverAssignedWorkers.collectAsStateWithLifecycle()
    // the server's count is the run's: another profile opened during the run has no limit to show
    val limit = serverWorkers?.takeIf { view.running && view.profile == TunnelManager.runTargetProfile() }
    val saved = stored ?: return
    val maximum = storedMaximum ?: return
    // while a finger moves the thumb the count follows it; the store gets the one it is let go on
    var dragged by remember(saved, maximum) { mutableStateOf<Int?>(null) }
    val value = dragged ?: saved
    // «Свой звонок» has one call, of the account's own making (this slider is shown for it alone)
    val calls = 1
    // D13 (card p3-teams-guests): «Без входа» has no warning zones — no account to protect, and no measured limit to warn
    // before (150 guests in 5 min met none, M-T7): the line is plain up to its 70, nothing is asked, nothing is said
    val plain = StreamsPlan.plain(view.access, view.identity, view.held)
    val teamsRun = view.access.teamsRun(view.identity, view.held)
    val zone = if (plain) StreamZone.Green else StreamsPlan.zone(value, calls)
    // «Динамически» (card p3-dynamic-streams) has a colour of its own, no zone's — under «Без входа» too
    val dynamic = WorkerCountPolicy.dynamic(value)
    val ink = dynamicInk(colors)
    val (zoneColor, zoneGround) = when {
        dynamic -> ink.text to ink.ground
        plain -> Csq.colors.accentText to Csq.colors.accentSoft
        else -> zone.colors()
    }

    // where the count does not fit beside the label — a narrow screen, a large font — it goes under the label, whole,
    // and the label is never broken inside its word
    val name = stringResource(R.string.tunnel_streams)
    FlowRow(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = Type.body, color = colors.text)
            IconBtn(
                Icons.help, stringResource(R.string.setting_about, name),
                { nav.open(Routes.info(InfoTopic.STREAMS)) }, small = true, tint = colors.faint,
            )
        }
        // the count in its pill, as the canvas has it, in its zone's colours
        Text(
            streamsWord(value),
            style = Type.figure, color = zoneColor, softWrap = false,
            modifier = Modifier.background(zoneGround, Shape.pill).padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
    StreamsTrack(
        value = value, maximum = maximum, calls = calls, mark = StreamsSlider.mark(limit, maximum), plain = plain,
        onChange = { dragged = it },
        onDone = {
            val picked = dragged
            val into = picked?.let { StreamsPlan.zone(it, calls) }
            when {
                picked == null || into == null || picked == saved -> dragged = null
                // into the orange or the red zone from a zone below it: asked about first, and stored only on the
                // answer (the thumb goes back meanwhile)
                !plain && into >= StreamZone.Orange && into > StreamsPlan.zone(saved, calls) -> {
                    dragged = null
                    nav.open(Routes.risk(view.profile, RiskKind.STREAMS, picked.toString()))
                }
                else -> TunnelManager.scope.launch { store.saveWorkersPerHash(picked) }
            }
        },
    )
    // the count the run asked for, while the one picked here waits for a reconnect; else, under «Динамически», what it
    // holds now, or what it does
    val waiting = view.now(RunKey.STREAMS) { it.streams }
    if (waiting != null) {
        NowLine(streamsWord(waiting))
    } else if (dynamic) {
        val line = stringResource(R.string.tunnel_streams_dynamic_line, pluralText(R.plurals.profile_streams, CsqttConstants.Tunnel.DYNAMIC_QUIET), StreamsSlider.dynamicReach(maximum))
        // card p3-teams-links (D23): «По ссылкам»'s guest in VK Teams links counts «Потоки» — the line says whose it is
        DynamicLine(view, if (teamsRun) stringResource(R.string.tunnel_streams_teams_guest, line) else line)
    }
    // what is recommended, said while the line has a part above it; in that part, and above it, what the count is
    val recommended = StreamsPlan.totalWithin(StreamsPlan.RECOMMENDED_PER_HASH, calls, maximum)
    when {
        plain || dynamic -> Unit
        zone == StreamZone.Red -> Text(
            stringResource(R.string.tunnel_streams_danger_plain, StreamsPlan.ORANGE_PER_HASH),
            style = Type.sub, color = colors.danger,
        )
        zone == StreamZone.Orange -> Text(
            stringResource(R.string.tunnel_streams_over_plain, StreamsPlan.RECOMMENDED_PER_HASH),
            style = Type.sub, color = colors.warn,
        )
        recommended < StreamsSlider.stops(maximum).last() -> Text(
            stringResource(R.string.tunnel_streams_recommended_plain, StreamsPlan.RECOMMENDED_PER_HASH),
            style = Type.sub, color = colors.muted,
        )
    }
    if (limit != null) Text(stringResource(R.string.tunnel_streams_limit, limit), style = Type.sub, color = colors.muted)
    // D23: under «Авто» the account is the reserve — what it takes if it steps in, said, with no slider of its own
    // (only where a VK link is: with none the account has nothing to join — the verify's V1)
    if (teamsRun && view.identity == VkIdentity.Auto && view.startHashes > 0) {
        Text(stringResource(R.string.tunnel_streams_teams_reserve, CsqttConstants.Tunnel.STREAMS_PER_HASH_DYNAMIC_TOP), style = Type.sub, color = colors.muted)
    }
}

/**
 * «Потоки на хеш» (plan VK-ACCOUNT-ENTRY §3.6; the canvas, vk-account-entry/streams-final): the streams «По хешам» opens
 * on every hash, 1–10 in steps of one. The count's badge and the line take the zone's colour — green to 5, orange from 6,
 * the colour changing at the notch on 5 (PerHashStreams.edge) — the scale says 1, 5 and 10 under their stops, and under it the total
 * the account opens: the hashes a start uses × the count. Above 5 an orange line says what that costs after a network
 * switch; nothing is asked. Stored when the thumb is let go.
 */
@Composable
private fun StreamsPerHash(view: TunnelView) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val store = view.store
    val stored by store.streamsPerHash.collectAsStateWithLifecycle(initialValue = null)
    val saved = stored ?: return
    var dragged by remember(saved) { mutableStateOf<Int?>(null) }
    val value = dragged ?: saved
    val orange = PerHashStreams.orange(value)
    // «Динамически» (card p3-dynamic-streams): its own colour, as on «Потоки»
    val dynamic = value == PerHashStreams.DYNAMIC
    val ink = dynamicInk(colors)
    val (zoneColor, zoneGround) = when {
        dynamic -> ink.text to ink.ground
        orange -> colors.warn to colors.warnSoft
        else -> colors.ok to colors.okSoft
    }
    val name = stringResource(R.string.tunnel_streams_per_hash_label)
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, style = Type.body, color = colors.text)
        IconBtn(
            Icons.help, stringResource(R.string.setting_about, name), { nav.open(Routes.info(InfoTopic.STREAMS_PER_HASH)) },
            small = true, tint = colors.faint,
        )
        Spacer(Modifier.weight(1f))
        Text(
            streamsWord(value), style = Type.figure, color = zoneColor, softWrap = false,
            modifier = Modifier.background(zoneGround, Shape.pill).padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
    val change by rememberUpdatedState<(Int) -> Unit> { dragged = it }
    val done by rememberUpdatedState {
        val picked = dragged
        if (picked != null && picked != saved) TunnelManager.scope.launch { store.saveStreamsPerHash(picked) } else dragged = null
    }
    val spoken = if (dynamic) stringResource(R.string.tunnel_streams_dynamic) else pluralText(R.plurals.profile_streams, value)
    Canvas(
        Modifier.fillMaxWidth().height(44.dp)
            .semantics {
                contentDescription = name
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(
                    value.toFloat(), PerHashStreams.DYNAMIC.toFloat()..PerHashStreams.MAX.toFloat(), PerHashStreams.MAX - PerHashStreams.DYNAMIC - 1,
                )
                setProgress { wanted ->
                    change(Math.round(wanted).coerceIn(PerHashStreams.DYNAMIC, PerHashStreams.MAX))
                    done()
                    true
                }
            }
            .focusable()
            .pointerInput(Unit) {
                val inset = 10.dp.toPx()
                detectTapGestures { offset ->
                    change(PerHashStreams.valueAt((offset.x - inset) / (size.width - 2 * inset).coerceAtLeast(1f)))
                    done()
                }
            }
            .pointerInput(Unit) {
                val inset = 10.dp.toPx()
                detectHorizontalDragGestures(onDragEnd = { done() }, onDragCancel = { done() }) { touch, _ ->
                    touch.consume()
                    change(PerHashStreams.valueAt((touch.position.x - inset) / (size.width - 2 * inset).coerceAtLeast(1f)))
                }
            },
    ) {
        val inset = 10.dp.toPx()
        val y = size.height / 2
        val width = size.width - 2 * inset
        val stroke = 4.dp.toPx()
        val thumb = PerHashStreams.fraction(value)
        // «Динамически»'s stretch first (0 up to 1); with a number picked the line goes on from it: green, and orange from
        // the notch on 5, under the scale's «5»
        val first = PerHashStreams.fraction(PerHashStreams.MIN)
        val edge = PerHashStreams.edge()
        dynamicStretch(ink, dynamic, PerHashStreams.fraction(CsqttConstants.Tunnel.STREAMS_PER_HASH_DYNAMIC_TOP), first, inset, width, y, stroke)
        if (!dynamic) {
            listOf(first to edge to colors.ok, edge to 1f to colors.warn).forEach { (span, color) ->
                val (from, to) = span
                drawLine(color.copy(alpha = 0.3f), Offset(inset + width * from, y), Offset(inset + width * to, y), stroke, StrokeCap.Butt)
                val filled = minOf(to, thumb)
                if (filled > from) drawLine(color, Offset(inset + width * from, y), Offset(inset + width * filled, y), stroke, StrokeCap.Butt)
            }
            drawRect(colors.surface, Offset(inset + width * edge - 1.dp.toPx(), y - stroke), Size(2.dp.toPx(), stroke * 2))
        }
        val at = inset + width * thumb
        drawCircle(colors.surface, 10.dp.toPx(), Offset(at, y))
        drawCircle(if (dynamic) ink.knob else zoneColor, 7.dp.toPx(), Offset(at, y))
    }
    // the scale: 1, 5 under 5 itself, 10; and the total under it, at its end
    Layout(
        content = {
            Text(PerHashStreams.MIN.toString(), style = Type.sub, color = colors.muted)
            Text(PerHashStreams.SAFE.toString(), style = Type.sub, color = colors.muted)
            Text(PerHashStreams.MAX.toString(), style = Type.sub, color = colors.muted)
        },
        modifier = Modifier.fillMaxWidth().offset(y = -LineRise),
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0)) }
        val inset = 10.dp.roundToPx()
        val width = constraints.maxWidth - 2 * inset
        val height = placeables.maxOf { it.height }
        layout(constraints.maxWidth, height) {
            listOf(PerHashStreams.MIN, PerHashStreams.SAFE, PerHashStreams.MAX).forEachIndexed { index, stop ->
                val center = inset + (width * PerHashStreams.fraction(stop)).toInt()
                val x = (center - placeables[index].width / 2).coerceIn(0, constraints.maxWidth - placeables[index].width)
                placeables[index].place(x, 0)
            }
        }
    }
    val hashes = PerHashStreams.hashes(view.startHashes)
    val waiting = view.now(RunKey.STREAMS) { it.streams }
    if (hashes == 0) {
        // no VK link a start would open streams on: said, never «× 3 = 0» (card p3-create-links)
        Text(
            stringResource(if (view.vkLinks > 0) R.string.tunnel_streams_links_dead else R.string.tunnel_streams_links_none),
            style = Type.sub, color = if (view.vkLinks > 0) colors.warn else colors.muted,
        )
    } else if (dynamic) {
        if (waiting == null) {
            DynamicLine(
                view,
                stringResource(
                    R.string.tunnel_streams_dynamic_per_link, pluralText(R.plurals.profile_streams, CsqttConstants.Tunnel.DYNAMIC_QUIET),
                    hashes, PerHashStreams.perLink(value), PerHashStreams.total(value, view.startHashes),
                ),
            )
        }
    } else {
        Text(
            stringResource(
                R.string.tunnel_streams_total, pluralText(R.plurals.hashes_count, hashes), value,
                pluralText(R.plurals.profile_streams, PerHashStreams.total(value, view.startHashes)),
            ),
            style = Type.sub, color = colors.muted, textAlign = TextAlign.End,
            modifier = Modifier.fillMaxWidth().offset(y = -LineRise),
        )
    }
    waiting?.let { NowLine(streamsWord(it)) }
    if (orange) Text(stringResource(R.string.tunnel_streams_per_hash_over), style = Type.sub, color = colors.warn)
}

/** A count as a screen says it: «Динамически» for 0 (card p3-dynamic-streams), else the number. */
@Composable
internal fun streamsWord(count: Int): String =
    if (WorkerCountPolicy.dynamic(count)) stringResource(R.string.tunnel_streams_dynamic) else count.toString()

/**
 * Under a «Динамически» track (card p3-dynamic-streams; the canvas relay-dynamic): while this profile's run holds it,
 * what the run holds now — «Сейчас: 3 — телефон в простое», «Сейчас: 20 — идёт загрузка»; on a server older than 2.6.0,
 * which cannot close a stream, the run holds its top for good: «Всегда 20 — сервер не обновлён» (card
 * p3-dynamic-old-server-line; the operator, 2026-12-11) —, else what it does ([idle]), short, at the line's end, drawn up
 * to the track as the total of «Потоки на ссылку» is.
 */
@Composable
private fun DynamicLine(view: TunnelView, idle: String) {
    val busy by TunnelManager.dynamicBusy.collectAsStateWithLifecycle()
    val held by TunnelManager.dynamicHeld.collectAsStateWithLifecycle()
    val shown by TunnelManager.shownWorkers.collectAsStateWithLifecycle()
    val here = view.running && view.profile == TunnelManager.runTargetProfile()
    when (StreamsLine.dynamicNow(here, busy, held, shown)) {
        StreamsLine.DynamicNow.Busy -> NowLine(stringResource(R.string.tunnel_streams_now_busy, shown))
        StreamsLine.DynamicNow.Quiet -> NowLine(stringResource(R.string.tunnel_streams_now_quiet, shown))
        // what the core says it holds (the server's limit under the top, a dead link's handover), not the streams up a moment
        StreamsLine.DynamicNow.Held -> Text(
            stringResource(R.string.tunnel_streams_held, held ?: shown),
            style = Type.sub.copy(fontWeight = FontWeight.Medium), color = Csq.colors.accentText,
        )
        StreamsLine.DynamicNow.Count -> NowLine(shown.toString())
        StreamsLine.DynamicNow.None -> Text(
            idle, style = Type.sub, color = Csq.colors.muted, textAlign = TextAlign.End,
            modifier = Modifier.fillMaxWidth().offset(y = -LineRise),
        )
    }
}

/**
 * The line of a track with «Динамически» first (card p3-dynamic-streams; the operator, 2026-12-10: «C - blue to violet»,
 * «I don't like the gap»). Picked: blue → violet as far as it grows ([reach]), faint beyond. A number picked: the first
 * stretch, up to [first], faint blue → violet, and the line goes on from it with no gap.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.dynamicStretch(
    ink: com.csqtt.client.ui.design.DynamicInk, picked: Boolean, reach: Float, first: Float, inset: Float, width: Float, y: Float, stroke: Float,
) {
    fun line(from: Float, to: Float, alpha: Float) {
        if (to <= from) return
        val brush = Brush.horizontalGradient(
            listOf(ink.from.copy(alpha = alpha), ink.to.copy(alpha = alpha)), startX = inset + width * from, endX = inset + width * to,
        )
        drawLine(brush, Offset(inset + width * from, y), Offset(inset + width * to, y), stroke, StrokeCap.Butt)
    }
    if (picked) {
        line(0f, reach, 1f)
        if (reach < 1f) drawLine(ink.to.copy(alpha = 0.3f), Offset(inset + width * reach, y), Offset(inset + width, y), stroke, StrokeCap.Butt)
    } else {
        line(0f, first, 0.3f)
    }
}

/** The track itself. A gesture outlives the composition it began in: what it reads, it reads through state. */
@Composable
private fun StreamsTrack(
    value: Int,
    maximum: Int,
    calls: Int,
    mark: Float?,
    onChange: (Int) -> Unit,
    onDone: () -> Unit,
    /** D13: one colour, no zones (a «Без входа» run). */
    plain: Boolean = false,
) {
    val colors = Csq.colors
    val top by rememberUpdatedState(maximum)
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    val stops = StreamsSlider.stops(maximum)
    val zone = if (plain) StreamZone.Green else StreamsPlan.zone(value, calls)
    val dynamic = WorkerCountPolicy.dynamic(value)
    val ink = dynamicInk(colors)
    val count = if (dynamic) stringResource(R.string.tunnel_streams_dynamic) else pluralText(R.plurals.profile_streams, value)
    // the zone is said, not only coloured
    val spoken = when {
        dynamic -> count
        zone == StreamZone.Orange -> stringResource(R.string.tunnel_streams_state_over, count)
        zone == StreamZone.Red -> stringResource(R.string.tunnel_streams_state_danger, count)
        else -> count
    }
    val name = stringResource(R.string.tunnel_streams)
    // where each zone ends on the line: the largest total that keeps every hash within the zone's count
    val ends = if (plain) {
        listOf(1f)
    } else {
        listOf(StreamsPlan.GREEN_PER_HASH, StreamsPlan.RECOMMENDED_PER_HASH, StreamsPlan.ORANGE_PER_HASH)
            .map { StreamsSlider.fraction(StreamsPlan.totalWithin(it, calls, stops.last()), maximum) } + 1f
    }
    val zoneColors = if (plain) listOf(colors.accent) else listOf(colors.ok, colors.accent, colors.warn, colors.danger)
    Canvas(
        Modifier.fillMaxWidth().height(44.dp)
            .semantics {
                contentDescription = name
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), stops.first().toFloat()..stops.last().toFloat(), (stops.size - 2).coerceAtLeast(0))
                setProgress { wanted ->
                    val picked = stops.minBy { kotlin.math.abs(it - wanted) }
                    change(picked)
                    done()
                    true
                }
            }
            .focusable()
            .pointerInput(Unit) {
                val inset = 10.dp.toPx()
                fun at(x: Float) = StreamsSlider.valueAt((x - inset) / (size.width - 2 * inset).coerceAtLeast(1f), top)
                detectTapGestures { offset ->
                    change(at(offset.x))
                    done()
                }
            }
            .pointerInput(Unit) {
                val inset = 10.dp.toPx()
                fun at(x: Float) = StreamsSlider.valueAt((x - inset) / (size.width - 2 * inset).coerceAtLeast(1f), top)
                detectHorizontalDragGestures(onDragEnd = { done() }, onDragCancel = { done() }) { touch, _ ->
                    touch.consume()
                    change(at(touch.position.x))
                }
            },
    ) {
        val inset = 10.dp.toPx()
        val y = size.height / 2
        val width = size.width - 2 * inset
        val thumb = StreamsSlider.fraction(value, maximum)
        val stroke = 4.dp.toPx()
        // «Динамически»'s stretch first (the track's 0 up to the first ten); then, with a number picked, the four zones
        // along the rest of the line, pale, and up to the thumb in full colour
        val first = StreamsSlider.fraction(WorkerCountPolicy.STEP, maximum)
        dynamicStretch(
            ink, dynamic, StreamsSlider.fraction(StreamsSlider.dynamicReach(maximum), maximum), first, inset, width, y, stroke,
        )
        var from = first
        if (!dynamic) ends.forEachIndexed { index, end ->
            if (end > from) {
                val color = zoneColors[index]
                drawLine(color.copy(alpha = 0.3f), Offset(inset + width * from, y), Offset(inset + width * end, y), stroke, StrokeCap.Butt)
                val filled = minOf(end, thumb)
                if (filled > from) drawLine(color, Offset(inset + width * from, y), Offset(inset + width * filled, y), stroke, StrokeCap.Butt)
                from = end
            }
        }
        // where one zone ends and the next begins: a notch in the line, so that the edge is seen without the colours
        // too (two pale zones side by side are near one colour)
        if (!dynamic) ends.dropLast(1).filter { it > first && it < 1f }.forEach { edge ->
            drawRect(colors.surface, Offset(inset + width * edge - 1.dp.toPx(), y - stroke), Size(2.dp.toPx(), stroke * 2))
        }
        // the server's limit: a tick across the track, taller than the track, so that it is read without its colour too
        if (mark != null) {
            drawRect(colors.text, Offset(inset + width * mark - 1.dp.toPx(), y - 7.dp.toPx()), Size(2.dp.toPx(), 14.dp.toPx()))
        }
        val at = inset + width * thumb
        drawCircle(colors.surface, 10.dp.toPx(), Offset(at, y))
        drawCircle(if (dynamic) ink.knob else zoneColors[zone.ordinal], 7.dp.toPx(), Offset(at, y))
    }
}

/** The profile's MTU (P1 Bt): a preset as picked, or a value of the user's own, stored only when it is one the tunnel can run. */
@Composable
private fun Mtu(view: TunnelView) {
    val colors = Csq.colors
    val store = view.store
    val scope = TunnelManager.scope
    // null until the store has answered: a profile left at the default stores nothing, and follows the default
    val stored by store.vpnMtu.collectAsStateWithLifecycle(initialValue = null)
    var customPicked by rememberSaveable { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(stored) {
        val value = stored ?: return@LaunchedEffect
        // an invalid draft is left in the field: only the profile's own value replaces it
        if (VpnMtu.parse(typed) != value) typed = value.toString()
    }
    val shown = stored ?: CsqttConstants.Vpn.DEFAULT_MTU
    val custom = customPicked || shown !in VpnMtu.PRESETS

    /**
     * The MTU is the VPN interface's, not the core's: with the tunnel on for this profile the interface is made again
     * with it, as it is for a change of «Маршруты» (the run reads its own profile). Stored first, since the service
     * reads the store.
     */
    fun save(mtu: Int) {
        scope.launch {
            store.saveVpnMtu(mtu)
            if (view.profile == TunnelManager.runTargetProfile()) TunnelManager.reloadVpn()
        }
    }

    SettingRow(stringResource(R.string.tunnel_mtu)) {
        Select(
            selected = if (custom) MTU_CUSTOM else shown.toString(),
            options = VpnMtu.PRESETS.map { it.toString() to it.toString() } + (MTU_CUSTOM to stringResource(R.string.tunnel_mtu_custom)),
            onSelect = { key ->
                val preset = key.toIntOrNull()
                customPicked = preset == null
                if (preset != null && preset != stored) save(preset)
            },
            description = stringResource(R.string.tunnel_mtu),
        )
    }
    if (custom) {
        Field(
            stringResource(R.string.tunnel_mtu_field, VpnMtu.RANGE.first, VpnMtu.RANGE.last), typed,
            { next ->
                typed = next.filter(Char::isDigit).take(4)
                // every valid MTU of four digits has an invalid prefix of three, so typing stores no value on the way
                VpnMtu.parse(typed)?.takeIf { it != stored }?.let(::save)
            },
            error = if (VpnMtu.parse(typed) == null) stringResource(R.string.tunnel_port_wrong_range, VpnMtu.RANGE.first, VpnMtu.RANGE.last) else null,
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
    Text(
        stringResource(R.string.tunnel_mtu_hint, VpnMtu.RANGE.first, VpnMtu.RANGE.last),
        style = Type.sub, color = colors.muted, modifier = Modifier.padding(bottom = if (view.runsHere) 0.dp else 4.dp),
    )
    if (view.runsHere) {
        Text(stringResource(R.string.tunnel_mtu_now), style = Type.sub, color = colors.muted, modifier = Modifier.padding(bottom = 4.dp))
    }
}
