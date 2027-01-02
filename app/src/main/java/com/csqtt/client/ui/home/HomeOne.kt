package com.csqtt.client.ui.home

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.csqtt.client.ProxyNote
import com.csqtt.client.proxyStopText
import com.csqtt.client.ui.design.proxyInk
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.Ref
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CallsWait
import com.csqtt.client.StopCause
import com.csqtt.client.providerStopText
import com.csqtt.client.ConnectionState
import com.csqtt.client.Disc
import com.csqtt.client.HomeLayout
import com.csqtt.client.HomeNotice
import com.csqtt.client.HomePick
import com.csqtt.client.PasswordFix
import com.csqtt.client.R
import com.csqtt.client.StartStage
import com.csqtt.client.StatusTone
import com.csqtt.client.Tap
import com.csqtt.client.TrafficSnapshot
import com.csqtt.client.TunnelManager
import com.csqtt.client.WifiCopy
import com.csqtt.client.formatTraffic
import com.csqtt.client.homePick
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.settings.rememberWifiNameAccess
import com.csqtt.client.ui.server.ink
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes

// Home's sizes (HomeText), which are this card's own
private val Status = HomeText.Status
private val Timer = HomeText.Timer
private val Line = HomeText.Line
private val CardShape = RoundedCornerShape(34.dp)

// Between the lines of the card. Under the logo there is none: the picture's own margin is the room between it and the
// status — a bit smaller than it was, and still more than between the lines (the operator, 2026-11-27).
private val LineGap = 10.dp

private val LogoSize = 172.dp

// Under the round button of the list, whose edge has no margin of its own
private val UnderButton = 14.dp

/**
 * The card's height at rest — the logo, the status and the time's place, at the default text size — with the room above and
 * under it. The card is placed where that is centred; what it says more opens downward ([HomeOne]).
 */
private val Rest = 292.dp

private val CardSide = 20.dp
private val CardTop = 20.dp
private val CardBottom = 22.dp

/** The room over and under the card, in which its shadow is drawn. */
private val OverCard = 10.dp
private val UnderCard = 26.dp

/** The speeds at their longest, alone and with the total: what fits is asked of these, so it does not change with the numbers. */
private val LongTraffic = (999.99 * (1L shl 30)).toLong().let { all ->
    val speed = (99.9 * (1L shl 20)).toLong()
    TrafficSnapshot(downBytesPerSecond = speed, upBytesPerSecond = speed, totalDown = all, hasSpeed = true)
}

/**
 * Whether the total stands beside the speeds. In large letters it is left out where the line would take two (the operator,
 * 2027-01-02: «Maybe hide the unnecessary information so that it fits?»); the notification has it. [width]: the line's.
 */
private fun Density.hasTotal(measurer: TextMeasurer, width: Int): Boolean =
    fontScale <= 1f || measurer.measure(formatTraffic(LongTraffic), Line, maxLines = 1, softWrap = false).size.width <= width

/**
 * And its height with all a connection says: the status, the time, the line under it, and the streams while they are news.
 * On a screen too low to hold that under the centred place, the card at rest sits that much higher, so that a connection
 * still does not move the button. Measured: in large letters the lines are higher, and there are more of them. [under]: what
 * the line under the time says besides the speeds ([underTime]); the longest of it counts.
 */
private class ConnectedHeight(private val density: Density, private val measurer: TextMeasurer, private val under: List<AnnotatedString>) {
    private var measuredFor = -1
    private var height = 0

    /** For a page [width] wide, measured once: it is asked for at every layout, and while a line opens that is every frame. */
    fun at(width: Int): Int {
        if (width != measuredFor) with(density) {
            val line = Constraints(maxWidth = (width - 2 * CardSide.roundToPx()).coerceAtLeast(0))
            fun high(words: AnnotatedString, style: TextStyle) = measurer.measure(words, style, constraints = line).size.height
            val traffic = AnnotatedString(formatTraffic(LongTraffic, total = hasTotal(measurer, line.maxWidth)))
            height = (OverCard + CardTop + LogoSize + LineGap * 3 + CardBottom + UnderCard).roundToPx() +
                high(AnnotatedString("0"), Status) + high(AnnotatedString("00:00:00"), Timer) + (under + traffic).maxOf { high(it, Line) } + high(AnnotatedString("0"), Line)
            measuredFor = width
        }
        return height
    }
}

/** What stands under the time before the speeds or in their place: the stages of a start, a proxy's lines, the wait for the server. */
@Composable
private fun underTime(proxy: Boolean): List<AnnotatedString> {
    val stages = StartStage.entries.map { AnnotatedString(stageText(it, proxy)) }
    val waits = hintText(if (proxy) R.string.proxy_hint_server_waiting else R.string.home_hint_server_waiting)
    val notes = if (proxy) listOf(ProxyNote.Waits, ProxyNote.NewPort(65_535), ProxyNote.NewPassword).map { proxyWords(it).first } else emptyList()
    return stages + waits + notes
}

/** The notes a connection leaves standing in the card: each one's height counts at rest as it does connected. */
private val HomeNotice.stands: Boolean
    get() = this == HomeNotice.NotificationsOff || this is HomeNotice.Outcome || this is HomeNotice.ServerQuestion || this is HomeNotice.ServerMessage

/** The heights of the notes that [stands], as they were last laid out. */
internal class StandingNotes {
    private val heights = mutableStateMapOf<HomeNotice, Int>()

    fun measured(notice: HomeNotice): Modifier = if (notice.stands) Modifier.onSizeChanged { heights[notice] = it.height } else Modifier

    fun height(notices: List<HomeNotice>): Int = notices.sumOf { if (it.stands) heights[it] ?: 0 else 0 }
}

/** «Прокси» on the C: how far it hangs under the C's place, and the room from there to the status, in each layout. */
private val BadgeUnderOne = 12.dp
private val BadgeUnderList = 10.dp
private val UnderBadge = 8.dp

/** What «Прокси» adds to the height at rest of «Одно подключение» and of the list. */
private val BadgeRoomOne = BadgeUnderOne + UnderBadge
private val BadgeRoomList = BadgeUnderList + UnderBadge - UnderButton

/** What the icon of «Раздать VPN» takes beside the card, on a phone held on its side. */
private val ShareRoom = 50.dp

/** The header's width with its margins, and between them. */
private val PageWidth = 720.dp
private val HeaderWidth = 680.dp

/** What Home's row of icons takes over the bars: the card ends above it. */
private val HomeIconsRoom = 84.dp

/** A place in that row: a button of 44 dp in the middle of a touch of 48. */
private val IconPlace = 48.dp

/**
 * Whether Home has its row of icons at the bottom (the operator, 2027-01-01): in «Одно подключение», on a phone held
 * upright. On its side there is no height for it, and the list has no room at its bottom.
 */
@Composable
private fun homeHasIconRow(layout: HomeLayout): Boolean =
    layout == HomeLayout.One && LocalConfiguration.current.run { screenWidthDp <= screenHeightDp }

/**
 * «Одно подключение», Home's default layout (the operator, 2026-11-26): the screen the app had, as it was — the logo
 * button in its card, centred between the header and the row of icons, the status in its state's colour, the timer, the
 * traffic, the streams while they are news. What it tells or asks is said in the card, as lines.
 *
 * How it moves (the operator, 2026-11-27, HomeMotion): no room is kept for a line that is not said. The card is placed
 * where it is centred at rest and stays there, so the button is under the finger through a connection; a line opens its
 * room downward and closes it, and the card's lower edge glides with it. The logo and the colours of the state turn
 * into the next one's.
 */
@Composable
internal fun HomeOne(view: HomeView) {
    val colors = Csq.colors
    val row = homeHasIconRow(HomeLayout.One)
    val badge = if (view.proxy) BadgeRoomOne else 0.dp
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val under = underTime(view.proxy)
    val full = remember(density, measurer, under) { ConnectedHeight(density, measurer, under) }
    val standing = remember { StandingNotes() }
    // where Home moves, the card glides to its new place with the note that comes or goes; on a turn of the phone it is there at once
    val glided = key(LocalConfiguration.current.screenWidthDp) { turningDp(with(density) { standing.height(view.notices).toDp() }, view.moves, "standing") }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
      Box(
          Modifier
              .padding(horizontal = 20.dp)
              .widthIn(max = if (view.shareRoom && !row) HeaderWidth else PageWidth)
              .padding(end = if (view.shareRoom && !row) ShareRoom else 0.dp)
              // where the card at rest is centred — higher on a screen too low for a connected card under that place; a
              // card with still more to say goes up as far as it must, and then scrolls
              .layout { measurable, constraints ->
                  if (!constraints.hasBoundedHeight) {
                      val card = measurable.measure(constraints.copy(minHeight = 0))
                      return@layout layout(card.width, card.height) { card.place(0, 0) }
                  }
                  val room = (constraints.maxHeight - if (row) HomeIconsRoom.roundToPx() else 0).coerceAtLeast(0)
                  val card = measurable.measure(constraints.copy(minHeight = 0, maxHeight = room))
                  val notes = if (view.moves) glided.value.roundToPx() else standing.height(view.notices)
                  val most = full.at(constraints.maxWidth) + badge.roundToPx() + notes
                  val top = ((room - (Rest + badge).roundToPx()) / 2).coerceAtMost(room - maxOf(card.height, most)).coerceAtLeast(0)
                  layout(card.width, room) { card.place(0, top) }
              }
              .verticalScroll(rememberScrollState())
              .padding(top = OverCard, bottom = UnderCard),
      ) {
        Column(
            modifier = Modifier
                .shadow(if (colors.isDark) 4.dp else 10.dp, CardShape)
                .clip(CardShape)
                .background(colors.surface)
                .border(1.dp, colors.lineSoft, CardShape)
                .padding(start = CardSide, top = CardTop, end = CardSide, bottom = CardBottom)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CardInside(view, HomeLayout.One, standing)
        }
        // in the card's corner and beside the clipped card, not inside it; 8 dp from its edges, as on the canvas
        if (!row) PickIcon(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp))
      }
      if (row) {
          HomeIcons(view, Modifier.align(Alignment.BottomCenter))
      } else view.shareIcon?.let { icon ->
          // under the header's gear: its middle on the gear's own
          Box(Modifier.padding(horizontal = 20.dp).widthIn(max = HeaderWidth).fillMaxWidth(), contentAlignment = Alignment.TopEnd) { icon(Modifier.offset(y = 2.dp)) }
      }
    }
}

/**
 * Home's icons, at the bottom right (the operator, 2027-01-01): «Раздать VPN» at the edge, the choice of a connection
 * beside it. A computer at the cable stands between the two while it is there (2027-01-02, «Before sharing») and moves
 * the choice one place. The buttons are 16 dp from the screen's edge and 28 dp over the bars.
 */
@Composable
private fun HomeIcons(view: HomeView, modifier: Modifier) {
    Row(
        modifier.widthIn(max = PageWidth).fillMaxWidth().padding(end = 14.dp, bottom = 26.dp),
        horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically,
    ) {
        PickIcon(Modifier)
        // not known yet whether sharing is offered: its place is kept, so the choice does not jump a moment after the start
        val icon = view.shareIcon
        val density = LocalDensity.current
        // the count of devices beside the icon grows as the tabs' labels do: larger, it would end past the screen's edge
        if (icon != null) CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.3f))) { icon(Modifier) }
        else if (view.shareRoom) Spacer(Modifier.size(IconPlace))
    }
}

/** What the time's place says, one of these at a time, each fading into the other: nothing under it moves for that. */
private enum class TimePlace { Time, Press, Empty }

/** Null: the place is closed. [TimePlace.Empty]: the store has not said yet whether a tap connects, the room is kept. */
private fun timePlace(view: HomeView): TimePlace? = when {
    view.state.paused -> null
    view.visuals.disc != Disc.Off -> TimePlace.Time
    view.visuals.hint == R.string.home_hint_start -> TimePlace.Press
    !view.loaded -> TimePlace.Empty
    else -> null
}

/** The room the time takes, which its own font makes: the line that takes its place stands in as much. */
@Composable
private fun rememberTimeHeight(): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(measurer, density) { with(density) { measurer.measure("00:00:00", Timer).size.height.toDp() } }
}

/** The height of [CardInside] at rest as the list draws it, in pixels, known before anything of it is drawn. */
@Composable
internal fun rememberStateRest(proxy: Boolean): Int {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val time = rememberTimeHeight()
    return remember(measurer, density, time, proxy) {
        with(density) {
            (if (proxy) BadgeRoomList.roundToPx() else 0) + LogoSize.roundToPx() + UnderButton.roundToPx() + measurer.measure("0", Status).size.height + LineGap.roundToPx() + time.roundToPx()
        }
    }
}

/** The notices drawn with the state in both layouts; the list has every other one as a card of its own. */
internal val HomeNotice.ofTheState: Boolean
    get() = this is HomeNotice.Captcha || this is HomeNotice.PausedOn || this is HomeNotice.PausedFor || this is HomeNotice.ProxyWaits

/**
 * The C, the state and what is said under it: the inside of «Одно подключение»'s card, which «Список» has as it is with no
 * card around it (the operator, 2026-12-18). [layout] is all that differs: «Одно подключение» says every notice here, as
 * lines, and its C is bare; «Список» says only those of the state, and its C is a round button.
 */
@Composable
internal fun ColumnScope.CardInside(view: HomeView, layout: HomeLayout, standing: StandingNotes? = null) {
    val colors = Csq.colors
    val state = view.state
    val one = layout == HomeLayout.One
    val on = state.powerIsOn || state is ConnectionState.Stopping
    val streams = rememberStreams(state)
    val said = if (one) view.notices else view.notices.filter { it.ofTheState }

    fun measured(notice: HomeNotice): Modifier = standing?.measured(notice) ?: Modifier

    val disc = view.visuals.disc
    Box(contentAlignment = Alignment.BottomCenter) {
      Logo(
        on, state.paused, view.proxy, canTap = view.visuals.tap != Tap.Nothing, glows = one && view.visuals.disc == Disc.On, description = tapDescription(view),
        moves = view.moves, modifier = if (one) Modifier else Modifier.cButton(disc, view.moves, view.proxy), onClick = view.actions.tap,
      )
      if (view.proxy) ProxyBadge(disc == Disc.On || disc == Disc.Busy, view.moves, Modifier.offset(y = if (one) BadgeUnderOne else BadgeUnderList))
    }
    StatusWord(
        stateLabel(view), view.visuals.status, view.proxy, view.moves,
        Modifier.padding(top = if (view.proxy) (if (one) BadgeRoomOne else BadgeUnderList + UnderBadge) else if (one) 0.dp else UnderButton),
    )

    // The time's place. A pause says there what it is for (the operator's own picture, 2026-12-03); while disconnected it is
    // where the way to connect is said, and with settings missing nothing is (the operator, 2026-12-18)
    val timeHeight = rememberTimeHeight()
    HomeLine(timePlace(view), kind = { it }, moves = view.moves) { now ->
        when (now) {
            TimePlace.Time -> Clock(on, view.proxy, view.moves)
            TimePlace.Press, TimePlace.Empty -> Box(
                Modifier.padding(top = LineGap).heightIn(min = timeHeight), contentAlignment = Alignment.Center,
            ) {
                if (now == TimePlace.Press) NoteLine(hintText(R.string.home_hint_start), colors.muted, hintSpoken(R.string.home_hint_start))
            }
        }
    }
    // every kind is drawn here, UNDER the time, its buttons in a row (the operator, 2026-12-03: «All notes as drawn»):
    // the state and the time never move for a note; the list does the same in its own way, and neither can leave one out
    Notes(view.moves) {
        for (notice in said) {
            // these two close the card, after the figures: here they take no room
            if (notice !is HomeNotice.NotificationsOff && notice !is HomeNotice.Outcome) {
                Column(
                    measured(notice).padding(top = LineGap),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(LineGap),
                ) {
                    when (notice) {
                        is HomeNotice.PausedOn -> NoteLine(stringResource(R.string.home_wifi_network, notice.network), colors.muted)
                        is HomeNotice.PausedFor -> NoteLine(notice.work.home, colors.muted)
                        HomeNotice.WifiNameUnknown -> {
                            NoteLine(WifiCopy.NAME_UNKNOWN, colors.warn)
                            // a run started in the background needs nothing from the user: the app's return re-reads the name
                            val access = rememberWifiNameAccess()
                            access.fixLabel?.let { TextBtn(it, access.fix) }
                        }
                        is HomeNotice.WifiOffer -> {
                            Text(WifiCopy.offer(notice.network), style = Type.bodyStrong, color = colors.text, textAlign = TextAlign.Center)
                            NoteLine(WifiCopy.OFFER_QUESTION, colors.muted)
                            NoteButtons {
                                TextBtn(stringResource(R.string.home_wifi_later), { view.actions.wifiAnswer(notice.network, null) })
                                TextBtn(stringResource(R.string.home_wifi_no_pause), { view.actions.wifiAnswer(notice.network, false) })
                                TextBtn(stringResource(R.string.home_wifi_pause), { view.actions.wifiAnswer(notice.network, true) })
                            }
                        }
                        is HomeNotice.Stopped -> {
                            NoteLine(notice.cause, colors.danger)
                            // «Авто» with no VK link for the account (card p3-teams-links, D27)
                            if (notice.toOwnCall && notice.cause == StopCause.NO_VK_LINKS) {
                                NoteLine(stringResource(R.string.home_no_vk_links_text), colors.muted)
                                NoteButtons {
                                    TextBtn(stringResource(R.string.tunnel_owner_hashes), { view.actions.openLinks(StopCause.linksKind(notice.cause)) })
                                    TextBtn(stringResource(R.string.home_to_own_call), view.actions.toOwnCall)
                                }
                            }
                            // card p3-dion (D34, D35, D42): both providers refused, or Dion's own stops — the line for its button
                            providerStopText(notice)?.let { text ->
                                NoteLine(stringResource(text), colors.muted)
                                NoteButtons {
                                    if (notice.toServer) TextBtn(stringResource(R.string.home_to_server), view.actions.toServer)
                                    if (notice.toVk) TextBtn(stringResource(R.string.home_choose_vk), view.actions.toVk)
                                    if (notice.toOwnCall) TextBtn(stringResource(R.string.home_to_own_call), view.actions.toOwnCall)
                                }
                            }
                            proxyStopText(notice)?.let { text ->
                                NoteLine(stringResource(text), colors.muted)
                                NoteButtons {
                                    if (notice.takePort != null && !notice.portTaken) TextBtn(stringResource(R.string.home_stopped_logs), view.actions.openLogs)
                                    notice.takePort?.let { port -> TextBtn(stringResource(R.string.proxy_take_port, port), { view.actions.takePort(port) }) }
                                    if (notice.newPassword) TextBtn(stringResource(R.string.proxy_create_password), view.actions.newProxyPassword)
                                }
                            }
                            // «Без входа» the guest path could not carry (card p3-teams-guests, D15)
                            if (notice.toAuto) {
                                NoteLine(
                                    stringResource(
                                        when (notice.cause) {
                                            StopCause.GUEST_CLOSED -> R.string.home_guest_closed_text
                                            else -> R.string.home_teams_dead_text
                                        },
                                    ),
                                    colors.muted,
                                )
                                NoteButtons {
                                    // D24 (card p3-teams-links): a VK Teams link of one's own helps too
                                    if (notice.links) TextBtn(stringResource(R.string.tunnel_owner_hashes), { view.actions.openLinks(StopCause.linksKind(notice.cause)) })
                                    TextBtn(stringResource(R.string.home_to_auto), view.actions.toAuto)
                                }
                            }
                            // the server refused the password (P3 B4b-2; the canvas, F-HomeOneRefused, F-HomeOneRefusedNoSsh)
                            when (val fix = notice.fix) {
                                is PasswordFix.FromServer -> TextBtn(stringResource(R.string.home_refresh_server), { view.actions.refreshFromServer(fix) })
                                PasswordFix.NoSsh -> {
                                    NoteLine(stringResource(R.string.home_no_ssh), colors.muted)
                                    NoteButtons {
                                        TextBtn(stringResource(R.string.home_open_tunnel), view.actions.openTunnel)
                                        TextBtn(stringResource(R.string.server_add_vps), view.actions.addVps)
                                    }
                                }
                                null -> Unit
                            }
                            if (notice.vkSignIn || notice.vkChoose || notice.appSettings) {
                                NoteButtons {
                                    if (notice.vkSignIn) TextBtn(stringResource(R.string.home_stopped_vk), view.actions.vkSignIn)
                                    if (notice.vkChoose) TextBtn(stringResource(R.string.home_stopped_choose), view.actions.vkChoose)
                                    // the cause asks for a setting, so it carries the way there
                                    if (notice.appSettings) TextBtn(stringResource(R.string.home_app_settings), view.actions.appSettings)
                                }
                            }
                        }
                        is HomeNotice.CallsWaits -> {
                            NoteLine(notice.wait.line, colors.muted)
                            when (notice.way) {
                                CallsWait.Way.SignIn -> TextBtn(stringResource(R.string.home_stopped_vk), view.actions.vkSignIn)
                                CallsWait.Way.ToAuto -> TextBtn(stringResource(R.string.home_to_auto), view.actions.toAuto)
                                CallsWait.Way.ToVk -> TextBtn(stringResource(R.string.home_choose_vk), view.actions.toVk)
                                CallsWait.Way.None -> Unit
                            }
                        }
                        is HomeNotice.ProxyWaits -> {
                            // what to do is the state's own line, over the time (stateLabel)
                            NoteLine(notice.wait.text, colors.muted)
                            TextBtn(notice.wait.how, view.actions.proxyGuide)
                        }
                        HomeNotice.Captcha -> Btn(
                            stringResource(R.string.home_captcha_solve), view.actions.openCaptcha, kind = BtnKind.Primary, small = true,
                        )
                        HomeNotice.NeedLink -> {
                            NoteLine(stringResource(R.string.home_need_link_title), colors.warn)
                            NoteButtons {
                                TextBtn(stringResource(R.string.home_add_link), view.actions.addProfile)
                                TextBtn(stringResource(R.string.home_open_tunnel), view.actions.openTunnel)
                            }
                        }
                        // what is missing, a line under the time as for the link (the canvas, F-HomeOneNoAccount,
                        // F-HomeOneFirst; the operator, 2026-12-03: «Нужна ссылка csqtt:// и вход в VK»)
                        HomeNotice.NeedAccount -> {
                            NoteLine(stringResource(R.string.home_need_account_title), colors.warn)
                            NoteButtons {
                                TextBtn(stringResource(R.string.tunnel_token), view.actions.vkToken)
                                TextBtn(stringResource(R.string.home_stopped_vk), view.actions.vkSignIn)
                            }
                        }
                        HomeNotice.NeedLinkAndAccount -> {
                            NoteLine(stringResource(R.string.home_need_both_line), colors.warn)
                            NoteButtons {
                                TextBtn(stringResource(R.string.home_add_link), view.actions.addProfile)
                                TextBtn(stringResource(R.string.home_stopped_vk), view.actions.vkSignIn)
                            }
                        }
                        // the layout's every question is said here, under the time: what was
                        // checked, and the way to the choice (the canvas, F-HomeOneQuestion)
                        is HomeNotice.ServerQuestion -> {
                            // what went wrong in its colour, the VPS and the step under it (§0 item 26, change 3)
                            NoteLine(notice.title, notice.tone?.ink() ?: colors.accentText)
                            if (notice.tone != null && notice.text.isNotEmpty()) NoteLine(notice.text, colors.muted)
                            TextBtn(stringResource(R.string.server_question_go), { view.actions.openServer(notice.vps) })
                        }
                        // S9: a server's message under the time, as every note here: what it is, whose, and its words
                        is HomeNotice.ServerMessage -> {
                            NoteLine(stringResource(R.string.messages_home_title), colors.accentText)
                            NoteLine(messageMeta(notice.message), colors.muted)
                            Text(notice.message.message.text, style = Type.body, color = colors.text, textAlign = TextAlign.Center)
                            NoteButtons {
                                TextBtn(stringResource(R.string.messages_home_all), view.actions.openMessages)
                                TextBtn(stringResource(R.string.messages_home_read), { view.actions.readMessage(notice.message) })
                            }
                        }
                        HomeNotice.NotificationsOff, is HomeNotice.Outcome -> Unit
                    }
                }
            }
        }
    }
    // a paused tunnel's two actions: the C resumes it, this button under its lines stops it (the operator, 2026-12-03)
    HomeLine(Unit.takeIf { state.paused }, moves = view.moves) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            view.visuals.hint?.let { NoteLine(hintText(it), colors.muted, Modifier.padding(top = LineGap).then(hintSpoken(it))) }
            Btn(stringResource(if (view.proxy) R.string.proxy_off else R.string.home_vpn_off), view.actions.stop, icon = Icons.power, small = true, modifier = Modifier.padding(top = 14.dp))
        }
    }
    // Under the time, one place for what a start is doing and for the speeds that follow it, then the streams
    // while their count is news: the state and the time above them never move.
    val traffic = rememberShowsTraffic(state)
    // card p3-server-gone (the operator's Q2 «A»; found missing by the live proof): the wait for the server says
    // in this place that the VPN comes back by itself
    val waitLine = view.visuals.hint?.takeIf { state is ConnectionState.WaitingForServer }
    HomeLine(view.proxyNote ?: if (traffic) Unit else view.stage ?: waitLine, kind = { it::class }, moves = view.moves) { now ->
        when (now) {
            is ProxyNote -> ProxyLine(now, view.actions, Modifier.padding(top = LineGap))
            is StartStage -> Text(
                stageText(now, view.proxy), style = Line, color = colors.muted, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = LineGap),
            )
            is Int -> NoteLine(hintText(if (view.proxy) R.string.proxy_hint_server_waiting else now), colors.muted, Modifier.padding(top = LineGap))
            else -> Traffic(Modifier.padding(top = LineGap))
        }
    }
    HomeLine(streams, moves = view.moves) { (up, running) ->
        NoteLine(stringResource(R.string.home_streams, up, running), colors.muted, Modifier.padding(top = LineGap))
    }

    Notes(view.moves) {
        for (notice in said) {
            when (notice) {
                HomeNotice.NotificationsOff -> Text(
                    stringResource(R.string.home_notifications_off), style = Line, color = colors.danger,
                    textAlign = TextAlign.Center,
                    modifier = measured(notice).padding(top = LineGap).clickable(role = Role.Button, onClick = view.actions.notificationSettings),
                )
                // a failure in the error colour; skipped nodes of a refresh that worked as a warning
                is HomeNotice.Outcome -> Column(measured(notice), horizontalAlignment = Alignment.CenterHorizontally) {
                    NoteLine(
                        notice.text,
                        when {
                            notice.bad -> colors.danger
                            notice.warn -> colors.warn
                            else -> colors.muted
                        },
                        Modifier.padding(top = LineGap),
                    )
                    // the certificate changed: the question about it is one tap from where it is said
                    notice.certOf?.let { url ->
                        TextBtn(stringResource(R.string.sub_cert_review), { view.actions.reviewCertificate(url) }, Modifier.padding(top = LineGap))
                    }
                }
                is HomeNotice.PausedOn, is HomeNotice.PausedFor, HomeNotice.WifiNameUnknown, is HomeNotice.WifiOffer,
                is HomeNotice.Stopped, HomeNotice.Captcha, HomeNotice.NeedLink, HomeNotice.NeedAccount, HomeNotice.NeedLinkAndAccount,
                is HomeNotice.ServerQuestion, is HomeNotice.ServerMessage, is HomeNotice.ProxyWaits, is HomeNotice.CallsWaits -> Unit
            }
        }
    }
}

/** «Прокси» on the C's lower edge, one place in every state. */
@Composable
private fun ProxyBadge(lit: Boolean, moves: Boolean, modifier: Modifier) {
    val colors = Csq.colors
    val ink = proxyInk(colors)
    val ground by turningColor(if (lit) ink.fill else colors.raised, moves, "badge-ground")
    val edge by turningColor(if (lit) ink.fill else colors.line, moves, "badge-edge")
    val word by turningColor(if (lit) Color.White else colors.muted, moves, "badge-word")
    Box(
        modifier.heightIn(min = 24.dp).background(ground, CircleShape).border(1.dp, edge, CircleShape).padding(horizontal = 12.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) { Text(stringResource(R.string.proxy_badge), style = Type.chip.copy(fontWeight = FontWeight.SemiBold), color = word) }
}

@Composable
private fun stageText(stage: StartStage, proxy: Boolean): String =
    stringResource(if (proxy && stage == StartStage.Vpn) R.string.proxy_stage else stage.text)

/** What a proxy no app has logged in to says under «Подключено», and the way in it. */
@Composable
private fun proxyWords(note: ProxyNote): Pair<AnnotatedString, String> {
    val (text, way) = when (note) {
        ProxyNote.Waits -> stringResource(R.string.proxy_note_waits) to stringResource(R.string.proxy_note_how)
        is ProxyNote.NewPort -> stringResource(R.string.proxy_note_port, note.port) to stringResource(R.string.proxy_copy_all)
        ProxyNote.NewPassword -> stringResource(R.string.proxy_note_password) to stringResource(R.string.proxy_copy_all)
    }
    val ink = proxyInk(Csq.colors).text
    return buildAnnotatedString {
        append("$text ")
        withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold)) { append(way) }
    } to way
}

/** That line: all of it is the way to what it asks for. */
@Composable
private fun ProxyLine(note: ProxyNote, actions: HomeActions, modifier: Modifier) {
    val (words, way) = proxyWords(note)
    NoteLine(
        words,
        Csq.colors.muted,
        modifier.clickable(role = Role.Button, onClickLabel = way, onClick = if (note == ProxyNote.Waits) actions.proxyGuide else actions.copyProxy),
    )
}

/**
 * The logo button. Its colour, its size and its strength turn with the state here, in a piece of their own: a frame of
 * that composes this picture again and nothing of the card around it (the operator, 2026-11-27: smooth and fast on the
 * worst phones). The size and the strength are read where they are drawn. [paused]: the C in the pause's colour, which
 * the blue one turns into (P3 B4b-2). [glows]: the C shines along its own shape. [modifier] is outside the button's own
 * clip and strength: the ground of the list's button.
 */
@Composable
private fun Logo(
    on: Boolean, paused: Boolean, proxy: Boolean, canTap: Boolean, glows: Boolean, description: String, moves: Boolean, modifier: Modifier, onClick: () -> Unit,
) {
    val lit = turningFloat(if (on) 1f else 0f, moves, "logo-lit")
    val strength = turningFloat(
        when {
            on -> 1f
            canTap -> 0.66f
            else -> 0.34f
        },
        moves, "logo-alpha",
    )
    val pause = turningFloat(if (paused) 1f else 0f, moves, "logo-pause")
    val glow = turningFloat(if (glows) 1f else 0f, moves, "logo-glow")
    // «Только прокси»: the violet C over the grey one, in place of the blue
    val violet = turningFloat(if (proxy) 1f else 0f, moves, "logo-proxy")
    val glowDrawn by remember(glow) { derivedStateOf { glow.value > 0f } }
    val colour = lit.value * (1f - violet.value)
    Box(
        modifier
            .size(LogoSize)
            .clip(CircleShape)
            .clickable(enabled = canTap, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .graphicsLayer {
                val size = lerp(0.96f, 1.06f, lit.value)
                scaleX = size
                scaleY = size
                alpha = strength.value
            },
    ) {
        // A picture of the C blurred, tinted here: Compose blurs nothing under Android 12. Only while connected, or fading
        if (glowDrawn) {
            val colors = Csq.colors
            val strength = if (colors.isDark) 0.86f else 0.74f
            Image(
                painter = painterResource(R.drawable.c_glow),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = glow.value * strength },
                colorFilter = ColorFilter.tint(if (proxy) proxyInk(colors).fill else colors.accent),
            )
        }
        Image(
            painter = painterResource(R.drawable.ic_c_logo),
            contentDescription = null,
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = (1f - pause.value) * (1f - lit.value * violet.value) },
            colorFilter = if (colour == 1f) null else ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(colour) }),
        )
        // only while paused, or fading in or out: no offscreen layer of it under a C that is not paused
        if (paused || pause.value > 0f) GradientC(PausedStart, PausedEnd, Modifier.fillMaxSize().graphicsLayer { alpha = pause.value })
        if (proxy || violet.value > 0f) {
            GradientC(ProxyStart, ProxyEnd, Modifier.fillMaxSize().graphicsLayer { alpha = (1f - pause.value) * lit.value * violet.value })
        }
    }
}

/**
 * The glow of the list's button, by the distance from its middle in dp: within the ring and outside it, as the operator
 * chose it (2026-12-18, «внутри и снаружи»). Gradients, not a blur, which Compose has none of under Android 12.
 */
private val GlowWithin = listOf(44f to 0f, 50f to 0.004f, 56f to 0.027f, 62f to 0.075f, 68f to 0.165f, 74f to 0.302f, 78f to 0.412f, 82f to 0.525f, 86f to 0.639f)
private val GlowOutside = listOf(86f to 0.62f, 90f to 0.522f, 94f to 0.424f, 98f to 0.329f, 104f to 0.2f, 110f to 0.11f, 116f to 0.051f, 122f to 0.016f, 128f to 0f)

/**
 * The round button of the list's C (the operator, 2026-12-18): the state's colour, light enough for the page to show
 * through, in a ring of it. It glows only while connected: «glow means everything is fine». All of it is read where it is
 * drawn, so a change redraws this and composes nothing.
 */
@Composable
private fun Modifier.cButton(disc: Disc, moves: Boolean, proxy: Boolean): Modifier {
    val colors = Csq.colors
    val dark = colors.isDark
    val violet = proxyInk(colors)
    val shining = if (proxy) violet.fill else colors.accent
    // the state's colour, how much of it the ground has and how much the ring
    val (ink, ground, ring) = when (disc) {
        Disc.On, Disc.Busy -> if (proxy) Triple(violet.ring, if (dark) 0.14f else 0.10f, if (dark) 0.45f else 0.35f) else if (dark) Triple(colors.accentText, 0.14f, 0.45f) else Triple(colors.accent, 0.10f, 0.35f)
        Disc.Warn, Disc.Paused -> if (dark) Triple(colors.warn, 0.10f, 0.45f) else Triple(colors.warn, 0.08f, 0.35f)
        Disc.Off, Disc.Dim -> if (dark) Triple(colors.muted, 0.08f, 0.30f) else Triple(colors.faint, 0.06f, 0.22f)
    }
    val groundNow = turningColor(ink.copy(alpha = ground), moves, "button-ground")
    val ringNow = turningColor(ink.copy(alpha = ring), moves, "button-ring")
    val glow = turningFloat(if (disc == Disc.On) 1f else 0f, moves, "button-glow")
    return drawWithCache {
        val width = 2.5.dp.toPx()
        val reach = GlowOutside.last().first
        val within = if (dark) 0.55f else 0.45f
        val outside = if (dark) 0.60f else 0.42f
        val stops = GlowWithin.map { (at, much) -> at / reach to shining.copy(alpha = much * within) } +
            GlowOutside.map { (at, much) -> at / reach to shining.copy(alpha = much * outside) }
        val shine = Brush.radialGradient(*stops.toTypedArray(), radius = reach.dp.toPx())
        onDrawBehind {
            drawCircle(groundNow.value)
            // a little short of the gradient's own end, on which some pixels come out in full colour
            if (glow.value > 0f) drawCircle(shine, radius = (reach - 1).dp.toPx(), alpha = glow.value)
            drawCircle(ringNow.value, radius = (size.minDimension - width) / 2, style = Stroke(width))
        }
    }
}

private val PausedStart = Color(0xFFE8913F)
private val PausedEnd = Color(0xFFA54C06)
private val ProxyStart = Color(0xFF9B7BFF)
private val ProxyEnd = Color(0xFF6A3DE8)

/**
 * The C of a state with a gradient of its own: a run of «Только прокси» in violet, and a paused tunnel's (the operator's own picture, 2026-12-03): no ring, the C itself in a gradient that ends in the
 * pause's colour, as the blue C's ends in the accent, with the same soft glow under it — ic_c_logo's geometry on its 108
 * grid, drawn at the logo's size. One orange in both themes, as the blue C is one (the operator, 2026-12-25).
 */
@Composable
private fun GradientC(start: Color, end: Color, modifier: Modifier) {
    Box(
        modifier.drawBehind {
            val radius = size.minDimension * 40f / 108f
            drawCircle(
                Brush.radialGradient(
                    0f to end.copy(alpha = 0.145f), 0.6f to end.copy(alpha = 0.04f), 1f to end.copy(alpha = 0f),
                    center = center, radius = radius,
                ),
                radius = radius,
            )
        },
    ) {
        Icon(
            Icons.c, contentDescription = null, tint = Color.White,
            modifier = Modifier.fillMaxSize().graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithCache {
                val brush = Brush.linearGradient(
                    listOf(start, end),
                    start = Offset(size.width * 28f / 108f, size.height * 36f / 108f),
                    end = Offset(size.width * 78f / 108f, size.height * 72f / 108f),
                )
                onDrawWithContent {
                    drawContent()
                    drawRect(brush, blendMode = BlendMode.SrcIn)
                }
            },
        )
    }
}

/** The status in its state's colour, which turns into the next one's in this piece alone. */
@Composable
private fun StatusWord(word: String, tone: StatusTone, proxy: Boolean, moves: Boolean, modifier: Modifier) {
    val colors = Csq.colors
    val color by turningColor(
        when (tone) {
            StatusTone.Accent -> if (proxy) proxyInk(colors).text else colors.accentText
            StatusTone.Warn -> colors.warn
            StatusTone.Danger -> colors.danger
            StatusTone.Muted -> colors.muted
        },
        moves, "status",
    )
    Text(word, style = Status, textAlign = TextAlign.Center, color = color, modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/** The run's time, in the accent while the power is on; its colour turns in this piece alone. */
@Composable
private fun Clock(on: Boolean, proxy: Boolean, moves: Boolean) {
    val colors = Csq.colors
    val color by turningColor(if (!on) colors.faint else if (proxy) proxyInk(colors).text else colors.accentText, moves, "timer")
    Uptime(Timer, color, Modifier.padding(top = LineGap))
}

/**
 * The card's notice lines of one place. Their room opens and closes as Home moves ([HomeView.moves]); only its
 * height is an event — on a turn of the phone the lines take their new width at once.
 */
@Composable
private fun Notes(moves: Boolean, content: @Composable ColumnScope.() -> Unit) {
    key(LocalConfiguration.current.screenWidthDp) {
        Column(
            Modifier.fillMaxWidth().then(if (moves) Modifier.animateContentSize(HomeMotion.spec()) else Modifier),
            horizontalAlignment = Alignment.CenterHorizontally, content = content,
        )
    }
}

/**
 * The way to another connection (the operator, 2026-11-27): this layout has no list, so one bare icon, as the header's
 * are, opens «Профили» — or, with a single connection, «Добавить профиль». Never the connection's name: it can be long.
 * Nothing is drawn until the store has said how many connections there are.
 */
@Composable
private fun PickIcon(modifier: Modifier) {
    val nav = LocalNav.current
    val entries by LocalStore.current.profileEntries.collectAsStateWithLifecycle(initialValue = null)
    when (homePick(entries ?: return)) {
        HomePick.Switch -> IconBtn(Icons.switch, stringResource(R.string.home_pick_switch), { nav.open(Routes.profiles()) }, modifier)
        HomePick.Add -> IconBtn(Icons.plus, stringResource(R.string.home_pick_add), { nav.open(Routes.addProfile()) }, modifier)
    }
}

@Composable
private fun NoteLine(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(text, style = Line, color = color, textAlign = TextAlign.Center, modifier = modifier)
}

@Composable
private fun NoteLine(text: AnnotatedString, color: Color, modifier: Modifier = Modifier) {
    Text(text, style = Line, color = color, textAlign = TextAlign.Center, modifier = modifier)
}

/** Live traffic (M-89), read only while shown; in a layer of its own: while bytes move it changes on every report. */
@Composable
private fun Traffic(modifier: Modifier = Modifier) {
    val traffic by TunnelManager.traffic.collectAsStateWithLifecycle()
    // the last report stays while the line fades out of a run that ended
    val last = remember { Ref<TrafficSnapshot>() }
    traffic?.let { last.value = it }
    val said = last.value ?: return
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth().graphicsLayer(), contentAlignment = Alignment.TopCenter) {
        val total = remember(measurer, density, constraints.maxWidth) { density.hasTotal(measurer, constraints.maxWidth) }
        Text(formatTraffic(said, total), style = Line, color = Csq.colors.muted, textAlign = TextAlign.Center)
    }
}

/**
 * A note's buttons, in a row under it (the operator, 2026-12-03: «All notes as drawn»): centred, and onto a second line
 * where they do not fit beside each other — a narrow phone, a large font — never cut (the verify of e567489, N1).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteButtons(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}
