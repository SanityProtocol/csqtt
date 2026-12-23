package com.csqtt.client.ui.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.Ref
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.StopCause
import com.csqtt.client.providerStopText
import com.csqtt.client.ConnectionState
import com.csqtt.client.HomeNotice
import com.csqtt.client.HomePick
import com.csqtt.client.PasswordFix
import com.csqtt.client.R
import com.csqtt.client.StartStage
import com.csqtt.client.StatusTone
import com.csqtt.client.Tap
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

/**
 * The card's height at rest — the logo, the status and the time, at the default text size — with the room above and
 * under it. The card is placed where that is centred; what it says more opens downward ([HomeOne]).
 */
private val Rest = 292.dp

/**
 * And its height with all a connection says: the speeds, and the streams while they are news — a line each, 16 sp
 * under [LineGap]. On a screen too low to hold that under the centred place, the card at rest sits that much higher,
 * so that a connection still does not move the button. (386 dp until the ping's line went: the main screen has no ping
 * until the lists get theirs — the operator, 2026-12-01.)
 */
private val Full = 344.dp

/** What the icon of «Раздать VPN» takes, over the card or beside it. */
private val ShareRoom = 50.dp

/** The header's own width between its margins, whose last icon the one of «Раздать VPN» stands under. */
private val HeaderWidth = 680.dp

/**
 * «Одно подключение», Home's default layout (the operator, 2026-11-26): the screen the app had, as it was — the logo
 * button in its card, centred between the header and the bar, the status in its state's colour, the timer, the traffic,
 * the streams while they are news. What it tells or asks is said in the card, as lines.
 *
 * How it moves (the operator, 2026-11-27, HomeMotion): no room is kept for a line that is not said. The card is placed
 * where it is centred at rest and stays there, so the button is under the finger through a connection; a line opens its
 * room downward and closes it, and the card's lower edge glides with it. The logo and the colours of the state turn
 * into the next one's.
 */
@Composable
internal fun HomeOne(view: HomeView) {
    val colors = Csq.colors
    val state = view.state
    val on = state.powerIsOn || state is ConnectionState.Stopping
    val canTap = view.visuals.tap != Tap.Nothing
    val description = tapDescription(view)
    val streams = rememberStreams(state)
    // the icon of «Раздать VPN» stands over the card; on a phone held on its side, beside it
    val aside = LocalConfiguration.current.run { screenWidthDp > screenHeightDp }
    val overCard = if (view.shareRoom && !aside) ShareRoom else 0.dp

    Box(Modifier.fillMaxSize().padding(horizontal = 20.dp), contentAlignment = Alignment.TopCenter) {
      Box(
          Modifier
              .widthIn(max = if (view.shareRoom && aside) HeaderWidth else 720.dp)
              .padding(end = if (view.shareRoom && aside) ShareRoom else 0.dp)
              // where the card at rest is centred — higher on a screen too low for a connected card under that place; a
              // card with still more to say goes up as far as it must, and then scrolls
              .layout { measurable, constraints ->
                  if (!constraints.hasBoundedHeight) {
                      val card = measurable.measure(constraints.copy(minHeight = 0))
                      return@layout layout(card.width, card.height) { card.place(0, 0) }
                  }
                  val room = constraints.maxHeight
                  val least = overCard.roundToPx().coerceAtMost(room)
                  val card = measurable.measure(constraints.copy(minHeight = 0, maxHeight = room - least))
                  val top = ((room - Rest.roundToPx()) / 2).coerceAtMost(room - maxOf(card.height, Full.roundToPx())).coerceAtLeast(least)
                  layout(card.width, room) { card.place(0, top) }
              }
              .verticalScroll(rememberScrollState())
              .padding(top = 10.dp, bottom = 26.dp),
      ) {
        Column(
            modifier = Modifier
                .shadow(if (colors.isDark) 4.dp else 10.dp, CardShape)
                .clip(CardShape)
                .background(colors.surface)
                .border(1.dp, colors.lineSoft, CardShape)
                .padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 22.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Logo(on, state.paused, canTap, description, view.moves, view.actions.tap)
            StatusWord(stateLabel(view), view.visuals.status, view.moves)

            // a pause says what it is for in the time's place, as the list does (the operator's own picture, 2026-12-03)
            HomeLine(Unit.takeIf { !state.paused }, moves = view.moves) { Clock(on, view.moves) }
            // every kind is drawn here, UNDER the time, its buttons in a row (the operator, 2026-12-03: «All notes as drawn»):
            // the state and the time never move for a note; the list does the same in its own way, and neither can leave one out
            Notes(view.moves) {
                for (notice in view.notices) {
                    // these two close the card, after the figures: here they take no room
                    if (notice !is HomeNotice.NotificationsOff && notice !is HomeNotice.Outcome) {
                        Column(
                            Modifier.padding(top = LineGap),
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
                                    // «Без входа» the guest path could not carry (card p3-teams-guests, D15, D16)
                                    if (notice.toAuto) {
                                        NoteLine(
                                            stringResource(
                                                when (notice.cause) {
                                                    StopCause.GUEST_CLOSED -> R.string.home_guest_closed_text
                                                    StopCause.TEAMS_LINKS_DEAD -> R.string.home_teams_dead_text
                                                    else -> R.string.home_guest_unreachable_text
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
                    Btn(stringResource(R.string.home_vpn_off), view.actions.stop, icon = Icons.power, small = true, modifier = Modifier.padding(top = 14.dp))
                }
            }
            // Under the time, one place for what a start is doing and for the speeds that follow it, then the streams
            // while their count is news: the state and the time above them never move.
            val traffic = rememberShowsTraffic(state)
            // card p3-server-gone (the operator's Q2 «A»; found missing by the live proof): the wait for the server says
            // in this place that the VPN comes back by itself, as the list's line does
            val waitLine = view.visuals.hint?.takeIf { state is ConnectionState.WaitingForServer }
            HomeLine(if (traffic) Unit else view.stage ?: waitLine, kind = { it::class }, moves = view.moves) { now ->
                when (now) {
                    is StartStage -> Text(
                        stringResource(now.text), style = Line, color = colors.muted, textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = LineGap),
                    )
                    is Int -> NoteLine(hintText(now), colors.muted, Modifier.padding(top = LineGap))
                    else -> Traffic(Modifier.padding(top = LineGap))
                }
            }
            HomeLine(streams, moves = view.moves) { (up, running) ->
                NoteLine(stringResource(R.string.home_streams, up, running), colors.muted, Modifier.padding(top = LineGap))
            }

            Notes(view.moves) {
                for (notice in view.notices) {
                    when (notice) {
                        HomeNotice.NotificationsOff -> Text(
                            stringResource(R.string.home_notifications_off), style = Line, color = colors.danger,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = LineGap).clickable(role = Role.Button, onClick = view.actions.notificationSettings),
                        )
                        // a failure in the error colour; skipped nodes of a refresh that worked as a warning
                        is HomeNotice.Outcome -> {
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
                        is HomeNotice.ServerQuestion, is HomeNotice.ServerMessage -> Unit
                    }
                }
            }
        }
        // in the card's corner and beside the clipped card, not inside it; 8 dp from its edges, as on the canvas
        CornerPick(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp))
      }
      view.shareIcon?.let { icon ->
          // under the header's gear: its middle on the gear's own
          Box(Modifier.widthIn(max = HeaderWidth).fillMaxWidth(), contentAlignment = Alignment.TopEnd) { icon(Modifier.offset(y = 2.dp)) }
      }
    }
}

/**
 * The logo button. Its colour, its size and its strength turn with the state here, in a piece of their own: a frame of
 * that composes this picture again and nothing of the card around it (the operator, 2026-11-27: smooth and fast on the
 * worst phones). The size and the strength are read where they are drawn. [paused]: the C in the pause's colour, which
 * the blue one turns into (P3 B4b-2).
 */
@Composable
private fun Logo(on: Boolean, paused: Boolean, canTap: Boolean, description: String, moves: Boolean, onClick: () -> Unit) {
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
    val colour = lit.value
    Box(
        Modifier
            .size(172.dp)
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
        Image(
            painter = painterResource(R.drawable.ic_c_logo),
            contentDescription = null,
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 1f - pause.value },
            colorFilter = if (colour == 1f) null else ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(colour) }),
        )
        // only while paused, or fading in or out: no offscreen layer of it under a C that is not paused
        if (paused || pause.value > 0f) PausedC(Modifier.fillMaxSize().graphicsLayer { alpha = pause.value })
    }
}

/**
 * A paused tunnel's C (the operator's own picture, 2026-12-03): no ring, the C itself in a gradient that ends in the
 * pause's colour, as the blue C's ends in the accent, with the same soft glow under it — ic_c_logo's geometry on its 108
 * grid, drawn at the logo's size.
 */
@Composable
private fun PausedC(modifier: Modifier) {
    val (start, end) = pauseLetterColors()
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
private fun StatusWord(word: String, tone: StatusTone, moves: Boolean) {
    val colors = Csq.colors
    val color by turningColor(
        when (tone) {
            StatusTone.Accent -> colors.accentText
            StatusTone.Warn -> colors.warn
            StatusTone.Danger -> colors.danger
            StatusTone.Muted -> colors.muted
        },
        moves, "status",
    )
    Text(word, style = Status, textAlign = TextAlign.Center, color = color, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/** The run's time, in the accent while the power is on; its colour turns in this piece alone. */
@Composable
private fun Clock(on: Boolean, moves: Boolean) {
    val colors = Csq.colors
    val color by turningColor(if (on) colors.accentText else colors.faint, moves, "timer")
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
 * The way to another connection (the operator, 2026-11-27): this layout has no list, so one bare icon in the card's
 * corner, as the header's are, opens «Профили» — or, with a single connection, «Добавить профиль». Never the
 * connection's name: it can be long. Nothing is drawn until the store has said how many connections there are.
 */
@Composable
private fun CornerPick(modifier: Modifier) {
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
    val last = remember { Ref<String>() }
    formatTraffic(traffic).takeIf { it.isNotEmpty() }?.let { last.value = it }
    val text = last.value ?: return
    Box(modifier.fillMaxWidth().graphicsLayer(), contentAlignment = Alignment.TopCenter) {
        Text(text, style = Line, color = Csq.colors.muted, textAlign = TextAlign.Center)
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
