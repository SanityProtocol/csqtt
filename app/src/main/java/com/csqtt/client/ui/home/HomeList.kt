package com.csqtt.client.ui.home

import com.csqtt.client.proxyStopText
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.HomeLayout
import com.csqtt.client.HomeNotice
import com.csqtt.client.PasswordFix
import com.csqtt.client.ui.server.ServerQuestionCard
import com.csqtt.client.HomeRooms
import com.csqtt.client.PingOwner
import com.csqtt.client.ProfileEntry
import com.csqtt.client.ProfileKind
import com.csqtt.client.ProfileOrder
import com.csqtt.client.ProfileSort
import com.csqtt.client.R
import com.csqtt.client.CallsWait
import com.csqtt.client.StopCause
import com.csqtt.client.providerStopText
import com.csqtt.client.TunnelManager
import com.csqtt.client.WifiCopy
import com.csqtt.client.noticeTime
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.settings.rememberWifiNameAccess
import com.csqtt.client.ui.profiles.AddProfileButton
import com.csqtt.client.ui.profiles.PingButton
import com.csqtt.client.ui.profiles.ProfileGroup
import com.csqtt.client.ui.profiles.SortMenu
import com.csqtt.client.ui.profiles.profileActs
import com.csqtt.client.ui.profiles.withPing
import com.csqtt.client.ui.profiles.withPings
import com.csqtt.client.ui.profiles.profileLine
import com.csqtt.client.ui.shell.FirstFrame
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.launch

// The list's own distances; its text sizes are Home's (HomeText). More room above the C than under the last line: what
// is tapped and read sits low in its place, nearer the thumb (the operator, 2026-11-27: «The content of that area must
// always be closer to the bottom than to the top»).
private val AboveC = 30.dp
private val BesideCards = 12.dp

// Between the state and «Профили»: more than between the state's own lines, so the two read as two (the operator,
// 2026-12-18)
private val AboveProfiles = 28.dp

// The least room under the profiles' card, the room beside the content, and the widest the content is
private val UnderCards = 16.dp

// The room between the notifications card and the C under it
private val UnderNotice = 6.dp
private val BesideScreen = 16.dp
private val MaxWidth = 720.dp

/** The header's margin: the icon of «Раздать VPN» stands under the gear. */
private val HeaderMargin = 20.dp

/** The room the list layout starts with, at each placement: a device test reads where the content stood from its first frame on. */
@VisibleForTesting
internal var homeAboveProbe: ((Int) -> Unit)? = null

/**
 * What a part of the list layout is to the content's place on the screen ([HomeRooms]): the notifications card over the
 * C, there at rest; the C and the state, which count by their height at rest ([rememberStateRest]); the cards, which come
 * and go; the profiles' card, whose room is kept on the first frames, before the store has said which profiles there are.
 */
private enum class Part { Above, State, Comes, Profiles, Share }

/**
 * «Список профилей», Home's other layout: what «Одно подключение» has inside its card ([CardInside]) with no card around
 * it and the C a round button (the operator, 2026-12-18), what the app tells or asks as cards, and the profiles to pick
 * from. Nothing has room kept for it: what comes and goes opens and closes its own (HomeMotion), and the profiles glide
 * with it.
 *
 * The whole stands in the middle of the screen's height while it is shorter than the screen (the operator, 2026-11-29:
 * «make the content centered vertically … If the list grows past the screen bottom - it's going to be displayed as it
 * is now») — by what is there at rest: the C, the status, the time or the line in its place, the profiles' card. That
 * place counts whether something is said in it or not: with settings missing the C stands where it would with a line. The
 * lines under it and the cards come and go: they take their room under the C and move it by nothing, and what then does
 * not fit goes past the screen's end, to be scrolled to (asked twice, the operator chose «C stays put» and «C never
 * moves»). The bar of changes that wait for a reconnect takes its height from the page as it comes and goes: the C's place
 * is worked out from the page's height without it ([FullHeight]). [HomeRooms] has the rule.
 */
@Composable
internal fun HomeList(view: HomeView) {
    val store = LocalStore.current
    val context = LocalContext.current
    val density = LocalDensity.current
    // null until the store has said which profiles there are
    val entries by store.profileEntries.collectAsStateWithLifecycle(initialValue = null)
    val known = entries != null
    // The C's place depends on the height of the profiles' card, and the first frames are drawn before the store has
    // answered: the card's height as last drawn on a screen of this shape is kept beside the theme (M-94), and its
    // room is left from the first frame — so the C does not jump when the rows come
    val firstFrame = remember(context) { FirstFrame(context) }
    val shape = "${LocalConfiguration.current.screenWidthDp}x${density.density}x${density.fontScale}"
    val kept = remember(shape) { firstFrame.homeListRoom(shape) }
    val stateRest = rememberStateRest(view.proxy)
    // what is lost without notifications is said before anything else, and stays until it is put right
    val (first, rest) = view.notices.partition { it is HomeNotice.NotificationsOff }
    // the room above the C: most of it is the notifications card's when that is there, and goes with that card's motion
    val aboveC = turningDp(if (first.isEmpty()) AboveC else UnderNotice, view.moves, "above-c")
    val page = "$shape/${LocalConfiguration.current.screenHeightDp}"

    Layout(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        content = {
            Box(Modifier.layoutId(Part.Above)) { Notices(first, view, above = true) }
            Column(Modifier.layoutId(Part.State), horizontalAlignment = Alignment.CenterHorizontally) { CardInside(view, HomeLayout.List) }
            // the captcha's button and what a pause is for are drawn in the state's own block
            Box(Modifier.layoutId(Part.Comes)) { Notices(rest.filterNot { it.ofTheState }, view) }
            Box(
                Modifier
                    .layoutId(Part.Profiles)
                    // A row that comes onto the main screen or leaves it changes the card's height, and with it the
                    // C's place: the card opens and closes as everything on Home does, and the C glides with it.
                    // Not before the rows were first drawn: their coming at a start is no event
                    .then(if (view.moves && known) Modifier.animateContentSize(HomeMotion.spec()) else Modifier)
                    .onSizeChanged { if (known) firstFrame.keepHomeListRoom(shape, it.height) },
            ) { Profiles(entries.orEmpty()) }
            view.shareIcon?.let { icon -> Box(Modifier.layoutId(Part.Share)) { icon(Modifier) } }
        },
    ) { measurables, constraints ->
        // what the screen gives: a scrolling parent hands its own height down as the least height of what it scrolls
        val viewport = constraints.minHeight
        val width = minOf(constraints.maxWidth, MaxWidth.roundToPx())
        val side = BesideScreen.roundToPx()
        val inner = Constraints.fixedWidth((width - 2 * side).coerceAtLeast(0))
        // in the corner beside the C and in nobody's way: it counts for no height
        val share = measurables.firstOrNull { it.layoutId == Part.Share }?.measure(Constraints())
        val parts = measurables.filter { it.layoutId != Part.Share }.map { it.layoutId as Part to it.measure(inner) }
        fun height(part: Part) = parts.sumOf { (id, placed) -> if (id == part) placed.height else 0 }
        // before the store has answered there are no rows yet: the room they had is theirs already
        val reserved = if (known) 0 else (kept - height(Part.Profiles)).coerceAtLeast(0)
        val under = UnderCards.roundToPx()
        val overC = aboveC.value.roundToPx()
        val total = parts.sumOf { it.second.height } + overC + reserved + under
        val atRest = height(Part.Above) + overC + stateRest + height(Part.Profiles) + reserved + under
        // The least room over the first thing of the rest: 30 dp over the C — none over the notifications card, which
        // stands at the content's very start — and between the two while that card opens or closes (the verify's N6:
        // with the card the content stood 15 dp over the middle)
        val least = AboveC * ((aboveC.value - UnderNotice) / (AboveC - UnderNotice))
        val above = HomeRooms.above(FullHeight.of(page, viewport), atRest, lead = ((least - UnderCards) / 2).roundToPx())
        layout(constraints.maxWidth, maxOf(viewport, above + total)) {
            homeAboveProbe?.invoke(above)
            var y = above
            for ((id, placed) in parts) {
                if (id == Part.State) y += overC
                // the C's glow reaches up to the notifications card: the card is drawn over it
                placed.place((constraints.maxWidth - width) / 2 + side, y, zIndex = if (id == Part.Above) 1f else 0f)
                y += placed.height
            }
            // under the header's gear; the notifications card, when it is there, is as wide as the screen
            val notice = parts.first().second.height
            share?.place((constraints.maxWidth + width) / 2 - HeaderMargin.roundToPx() - share.width, if (notice > 0) above + notice else 2.dp.roundToPx())
        }
    }
}

/**
 * The cards of one place, with their distance from what is beside them. Their room opens and closes as Home moves
 * ([HomeView.moves]); only its height is an event — on a turn of the phone the cards take their new
 * width at once, so the room is made anew for each width.
 */
@Composable
private fun Notices(notices: List<HomeNotice>, view: HomeView, above: Boolean = false) {
    key(LocalConfiguration.current.screenWidthDp) {
        Column(Modifier.fillMaxWidth().then(if (view.moves) Modifier.animateContentSize(HomeMotion.spec()) else Modifier)) {
            for (notice in notices) {
                Box(Modifier.padding(top = if (above) 0.dp else BesideCards, bottom = if (above) BesideCards else 0.dp)) { ListNotice(notice, view) }
            }
        }
    }
}

/**
 * The height «Главная» has with nothing over the tab bar: the tallest it was handed on a screen of this shape. The bar
 * of changes that wait for a reconnect stands over the tab bar and takes its height from the page while it is there; the
 * C's place is worked out from the height without it, so the bar's coming and going moves the C by nothing — the list's
 * end goes under it, to be scrolled to (the operator, 2026-11-29: «C never moves»; the verify's N3). Kept for the life
 * of the process: «Главная» is made again at every return to its tab.
 */
private object FullHeight {
    private var page = ""
    private var height = 0

    fun of(page: String, now: Int): Int {
        if (page != this.page) {
            this.page = page
            height = 0
        }
        if (now > height) height = now
        return height
    }
}

/** One notice as the list draws it. Every kind has its branch: a kind added later does not compile until it is drawn. */
@Composable
private fun ListNotice(notice: HomeNotice, view: HomeView) {
    val colors = Csq.colors
    val actions = view.actions
    when (notice) {
        HomeNotice.NotificationsOff -> Row(
            Modifier.fillMaxWidth().clip(Shape.card).background(colors.warnSoft).padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.bellOff, contentDescription = null, modifier = Modifier.size(22.dp), tint = colors.warn)
            Text(stringResource(R.string.home_notifications_off), style = Type.fact, color = colors.text, modifier = Modifier.weight(1f))
            Btn(stringResource(R.string.home_notifications_enable), actions.notificationSettings, small = true)
        }
        is HomeNotice.Stopped -> NoticeCard(
            Icons.alert, colors.danger,
            // VK refused the selected account (the canvas, F-HomeStoppedChoose): what to do, then which account and when
            when (notice.cause) {
                StopCause.VK_ACCOUNT_REFUSED -> stringResource(R.string.home_stopped_choose_title)
                // «С сервера» with no logins, the server unreachable, no account (card p3-vk-server-calls, D6; the canvas,
                // F-HomeServerUnreachable): what happened, then the sentence of what to do
                StopCause.SERVER_UNREACHABLE -> stringResource(R.string.home_server_unreachable_title)
                else -> notice.cause
            },
            // no VK account on the phone (the canvas's no-account card): why, and that nothing was started
            if (notice.cause == StopCause.SERVER_UNREACHABLE) stringResource(R.string.home_server_unreachable_text)
            // «Без входа» the guest path could not carry (card p3-teams-guests, D15): what helps, under the cause
            else if (notice.cause == StopCause.GUEST_CLOSED) stringResource(R.string.home_guest_closed_text)
            else if (notice.cause == StopCause.TEAMS_LINKS_DEAD) stringResource(R.string.home_teams_dead_text)
            else if (notice.cause == StopCause.NO_VK_LINKS) stringResource(R.string.home_no_vk_links_text)
            // card p3-dion (D34, D35, D42): what helps, under the cause, for the button it has
            else if (providerStopText(notice) != null) stringResource(providerStopText(notice)!!)
            else if (proxyStopText(notice) != null) stringResource(proxyStopText(notice)!!)
            else if (notice.cause == StopCause.VK_SIGN_IN) stringResource(R.string.home_stopped_no_account) else notice.refused?.let { refused ->
                val at = noticeTime(refused.refusedAt)
                if (refused.userId.isEmpty()) stringResource(R.string.home_stopped_refused, at)
                else stringResource(R.string.home_stopped_refused_id, refused.userId, at)
            } ?: (stringResource(R.string.home_stopped_itself) + if (notice.fix == PasswordFix.NoSsh) " ${stringResource(R.string.home_no_ssh)}." else ""),
            edge = colors.danger,
        ) {
            // a start refused for no account started nothing, so the logs have nothing of it (the canvas's no-account card:
            // «Войти в VK» alone)
            // D24 (card p3-teams-links): the «no VK Teams link works» stop has no «Логи» — its two ways out instead
            if (notice.cause != StopCause.VK_SIGN_IN && notice.cause != StopCause.SERVER_UNREACHABLE && !notice.links && !notice.portTaken && !notice.newPassword) {
                Btn(stringResource(R.string.home_stopped_logs), actions.openLogs, small = true)
            }
            if (notice.links) Btn(stringResource(R.string.tunnel_owner_hashes), { actions.openLinks(StopCause.linksKind(notice.cause)) }, small = true)
            // the server refused the password (P3 B4b-2): read it from the server, or mend the profile by hand
            when (val fix = notice.fix) {
                is PasswordFix.FromServer ->
                    Btn(stringResource(R.string.home_refresh_server), { actions.refreshFromServer(fix) }, kind = BtnKind.Primary, small = true)
                PasswordFix.NoSsh -> {
                    Btn(stringResource(R.string.home_open_tunnel), actions.openTunnel, small = true)
                    Btn(stringResource(R.string.server_add_vps), actions.addVps, kind = BtnKind.Primary, small = true)
                }
                null -> Unit
            }
            if (notice.toAuto) Btn(stringResource(R.string.home_to_auto), actions.toAuto, kind = BtnKind.Primary, small = true)
            if (notice.toOwnCall) Btn(stringResource(R.string.home_to_own_call), actions.toOwnCall, kind = BtnKind.Primary, small = true)
            if (notice.toServer) Btn(stringResource(R.string.home_to_server), actions.toServer, kind = BtnKind.Primary, small = true)
            if (notice.toVk) Btn(stringResource(R.string.home_choose_vk), actions.toVk, kind = BtnKind.Primary, small = true)
            notice.takePort?.let { port -> Btn(stringResource(R.string.proxy_take_port, port), { actions.takePort(port) }, kind = BtnKind.Primary, small = true) }
            if (notice.newPassword) Btn(stringResource(R.string.proxy_create_password), actions.newProxyPassword, kind = BtnKind.Primary, small = true)
            if (notice.vkSignIn) Btn(stringResource(R.string.home_stopped_vk), actions.vkSignIn, kind = BtnKind.Primary, small = true)
            if (notice.vkChoose) Btn(stringResource(R.string.home_stopped_choose), actions.vkChoose, kind = BtnKind.Primary, small = true)
            if (notice.appSettings) Btn(stringResource(R.string.home_app_settings), actions.appSettings, kind = BtnKind.Primary, small = true)
        }
        is HomeNotice.CallsWaits -> NoticeCard(Icons.alert, colors.warn, notice.wait.whom.title, notice.wait.text, edge = colors.warn) {
            when (notice.way) {
                CallsWait.Way.SignIn -> Btn(stringResource(R.string.home_stopped_vk), actions.vkSignIn, kind = BtnKind.Primary, small = true)
                CallsWait.Way.ToAuto -> Btn(stringResource(R.string.home_to_auto), actions.toAuto, kind = BtnKind.Primary, small = true)
                CallsWait.Way.ToVk -> Btn(stringResource(R.string.home_choose_vk), actions.toVk, kind = BtnKind.Primary, small = true)
                CallsWait.Way.None -> Unit
            }
        }
        is HomeNotice.WifiOffer -> NoticeCard(Icons.wifi, colors.accentText, WifiCopy.offer(notice.network), WifiCopy.OFFER_QUESTION, ground = colors.accentSoft) {
            TextBtn(stringResource(R.string.home_wifi_later), { actions.wifiAnswer(notice.network, null) })
            Btn(stringResource(R.string.home_wifi_no_pause), { actions.wifiAnswer(notice.network, false) }, small = true)
            Btn(stringResource(R.string.home_wifi_pause), { actions.wifiAnswer(notice.network, true) }, kind = BtnKind.Primary, small = true)
        }
        HomeNotice.WifiNameUnknown -> {
            // a run started in the background needs nothing from the user: the app's return re-reads the name
            val access = rememberWifiNameAccess()
            NoticeCard(Icons.wifi, colors.warn, WifiCopy.NAME_UNKNOWN, null, ground = colors.warnSoft) {
                access.fixLabel?.let { Btn(it, access.fix, kind = BtnKind.Primary, small = true) }
            }
        }
        HomeNotice.NeedLink -> NoticeCard(
            Icons.info, colors.warn, stringResource(R.string.home_need_link_title), stringResource(R.string.home_need_link_text),
            ground = colors.warnSoft,
        ) {
            Btn(stringResource(R.string.home_add_link), actions.addProfile, small = true)
            Btn(stringResource(R.string.home_open_tunnel), actions.openTunnel, kind = BtnKind.Primary, small = true)
        }
        // no VK account on the phone, said before a tap (the canvas, F-HomeNoAccount; the operator, 2026-12-03)
        HomeNotice.NeedAccount -> NoticeCard(
            Icons.info, colors.warn, stringResource(R.string.home_need_account_title), stringResource(R.string.home_need_account_text),
            ground = colors.warnSoft,
        ) {
            Btn(stringResource(R.string.tunnel_token), actions.vkToken, small = true, icon = Icons.clipboard)
            Btn(stringResource(R.string.home_stopped_vk), actions.vkSignIn, kind = BtnKind.Primary, small = true, icon = Icons.user)
        }
        // the first run: the link and the account, one card (the canvas, F-HomeFirst; the operator: «Б - one card»)
        HomeNotice.NeedLinkAndAccount -> NoticeCard(
            Icons.info, colors.warn, stringResource(R.string.home_need_both_title), stringResource(R.string.home_need_both_text),
            ground = colors.warnSoft,
        ) {
            Btn(stringResource(R.string.home_add_link), actions.addProfile, small = true)
            Btn(stringResource(R.string.home_stopped_vk), actions.vkSignIn, kind = BtnKind.Primary, small = true, icon = Icons.user)
        }
        is HomeNotice.Outcome -> {
            val tone = when {
                notice.bad -> colors.danger
                notice.warn -> colors.warn
                else -> colors.line
            }
            val certOf = notice.certOf
            Row(
                Modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, tone, Shape.card)
                    // the certificate changed: the card opens the question about it (the canvas, F-HomeWifi)
                    .then(if (certOf != null) Modifier.clickable(role = Role.Button) { actions.reviewCertificate(certOf) } else Modifier)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(if (notice.bad || notice.warn) Icons.alert else Icons.check, contentDescription = null, modifier = Modifier.size(22.dp),
                    tint = if (notice.bad || notice.warn) tone else colors.ok)
                Text(notice.text, style = Type.fact, color = colors.text, modifier = Modifier.weight(1f))
                if (certOf != null) Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.faint)
            }
        }
        is HomeNotice.ServerQuestion -> ServerQuestionCard(notice.title, notice.text, notice.action, { actions.openServer(notice.vps) }, tone = notice.tone)
        // S9 (F-HomeMessage): the newest unread message of a server, under the figures
        is HomeNotice.ServerMessage -> MessageCard(notice.message, actions.openMessages) { actions.readMessage(notice.message) }
        // drawn in the state's own block: the button under the status, the network or the work in the timer's place
        HomeNotice.Captcha, is HomeNotice.PausedOn, is HomeNotice.PausedFor, is HomeNotice.ProxyWaits -> Unit
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoticeCard(
    icon: ImageVector,
    tint: Color,
    title: String,
    text: String?,
    ground: Color = Csq.colors.surface,
    edge: Color = Color.Transparent,
    actions: @Composable () -> Unit,
) {
    val colors = Csq.colors
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(ground).border(1.dp, edge, Shape.card).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = tint)
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.bodyStrong, color = colors.text)
                if (text != null) Text(text, style = Type.sub, color = colors.text)
            }
        }
        // the buttons end the card on the right, and go under one another where they do not fit side by side
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { actions() }
    }
}

/**
 * «Профили»: how they are ordered, every one that is on the main screen — as many as the user put there (the operator,
 * 2026-11-29: «not limiting the list to 3 items») — and the way to all of them. A tap picks one; a swipe left, or ⋮,
 * gives its actions; a long press lifts it to be put elsewhere; «+» adds one. The whole screen scrolls as one.
 */
@Composable
private fun Profiles(entries: List<ProfileEntry>) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val colors = Csq.colors
    val sort by store.profileSort.collectAsStateWithLifecycle(initialValue = ProfileSort.Custom)
    val order by store.profileOrder.collectAsStateWithLifecycle(initialValue = emptyList())
    val active by store.connectionProfile.collectAsStateWithLifecycle(initialValue = -1)
    // every profile in the lists' order, and of them those on the main screen: a move here is made in the first, so the
    // rows that are off the main screen keep the order «Профили» shows them in (the review's F5)
    // card p3-b9-ping: the lists' one check, its figures in both lists; «По пингу» orders by them
    val pings by PingOwner.state.collectAsStateWithLifecycle()
    val pinged = remember(entries, pings) { entries.withPings(pings) }
    val listed = remember(pinged, sort, order) { ProfileOrder.listed(pinged, sort, order) }
    val shown = remember(listed) { listed.filterNot { it.hidden } }
    if (shown.isEmpty()) return
    val acts = profileActs()

    Column(Modifier.padding(top = AboveProfiles), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.home_profiles), style = Type.section, color = colors.muted)
            SortMenu(sort) { picked -> TunnelManager.scope.launch { store.saveProfileSort(picked) } }
            Spacer(Modifier.weight(1f))
            PingButton(shown)
            Spacer(Modifier.width(8.dp))
            // the one filled control of the section (the operator, 2026-11-25): it adds a profile
            AddProfileButton()
        }
        ProfileGroup(
            rows = shown, flat = listed, order = order, sort = sort, connection = active, acts = acts, eye = false,
            // every profile and subscription is in the sheet — those that are not on the main screen too. With one
            // profile it would hold nothing more than this row, unless that one is a subscription's node: its
            // subscription is refreshed, edited and deleted there
            footer = if (entries.size > 1 || entries.any { it.kind == ProfileKind.Subscription }) {
                {
                    Row(
                        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                            .drawBehind { drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                            .clickable(role = Role.Button) { nav.open(Routes.profiles()) }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.home_all_profiles, entries.size), style = Type.button, color = colors.accentText,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.faint)
                    }
                }
            } else {
                null
            },
        ) { profileLine(it).withPing(it, pings) }
        // F-HomePing: while the check with the VPN off runs, what it goes through
        if (pings.running) {
            Text(
                stringResource(R.string.ping_idle_note), style = Type.sub, color = colors.muted,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}
