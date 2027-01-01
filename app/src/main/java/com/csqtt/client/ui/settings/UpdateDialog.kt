package com.csqtt.client.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.AppReleaseInfo
import com.csqtt.client.AppUpdates
import com.csqtt.client.CableLook
import com.csqtt.client.R
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareState
import com.csqtt.client.TunnelManager
import com.csqtt.client.UpdateFail
import com.csqtt.client.UpdateRun
import com.csqtt.client.UpdateStep
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.Prog
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * «Доступно обновление» (P3 B6b-2, F-Update; D13, M-91) and what follows «Обновить» ([UpdateRun]): over every screen while
 * [AppUpdates.offer] holds a release. Back or a tap beside it answers «Позже» (a day): there is no third way that leaves it to
 * come back in an hour. Over a running download they only put the dialog away, and its end brings it back.
 */
@Composable
internal fun UpdateOfferDialog() {
    val offer by AppUpdates.offer.collectAsStateWithLifecycle()
    val release = offer ?: return
    val step by UpdateRun.step.collectAsStateWithLifecycle()
    val hidden by UpdateRun.hidden.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val store = LocalStore.current
    val owners = LocalOwners.current
    val postponed = stringResource(R.string.update_postponed)
    val later = {
        AppUpdates.postpone(store, release)
        owners.messages.show(postponed)
    }
    val page = {
        AppUpdates.toPage(store)
        openOutside(context, release.releaseUrl, owners.messages)
    }
    val start = { UpdateRun.start(context, store, release, owners.deploy, page) }
    LaunchedEffect(release) { UpdateRun.offered(context, release) }
    LifecycleResumeEffect(release) {
        UpdateRun.returned(context, start)
        onPauseOrDispose { }
    }
    if (hidden) return
    when (val now = step) {
        null -> Offer(release, later, start)
        UpdateStep.Allow -> Allow(later, page)   // «Позже» is Back there: a switch that does not turn needs the page more
        is UpdateStep.Downloading -> Loading(release, now)
        is UpdateStep.Ready -> Ready(now, later, start)
        UpdateStep.Installing -> UpdateFrame(stringResource(R.string.update_installing, release.version), UpdateRun::hide) {
            Prog(1f)
            Closes()
        }
        is UpdateStep.Failed -> Failed(now, later, page, start)
    }
}

@Composable
private fun UpdateFrame(
    title: String, onDismiss: () -> Unit, actions: (@Composable RowScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit,
) = DialogFrame(title, onDismiss = onDismiss, actions = actions, content = content)

@Composable
private fun Offer(release: AppReleaseInfo, later: () -> Unit, start: () -> Unit) {
    val colors = Csq.colors
    val file = release.file
    UpdateFrame(
        stringResource(R.string.update_title), later,
        actions = {
            TextBtn(stringResource(R.string.update_later), later)
            Btn(
                stringResource(R.string.update_update), start, WIDE, kind = BtnKind.Primary, icon = Icons.download,
                onClickLabel = if (file == null) stringResource(R.string.about_opens_outside) else null,
            )
        },
    ) {
        val shown = release.version
        Text(stringResource(if (file == null) R.string.update_text_page else R.string.update_text, shown), style = Type.body, color = colors.text)
        Row(
            Modifier.fillMaxWidth().clip(Shape.context).background(colors.raised).border(1.dp, colors.lineSoft, Shape.context)
                .defaultMinSize(minHeight = 44.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                val day = releaseDay(release.publishedAt)
                Text(
                    if (day != null) stringResource(R.string.update_release_day, shown, day) else stringResource(R.string.update_release, shown),
                    style = Type.body, color = colors.text,
                )
                if (release.notes.isNotEmpty()) {
                    Text(release.notes, style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (release.prerelease) Chip(stringResource(R.string.update_prerelease), kind = ChipKind.Warn, small = true)
        }
        if (file == null) Text(stringResource(R.string.update_later_note), style = Type.sub, color = colors.muted)
        else Closes(stringResource(R.string.update_size, wholeMegabytes(file.size)))
    }
}

/** The user sees before the tap, and not after it, that the app closes and what stops with it. */
@Composable
private fun Closes(before: String? = null, main: Boolean = false) {
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val proxy by TunnelManager.proxyShown.collectAsStateWithLifecycle()
    val sharing by ShareManager.state.collectAsStateWithLifecycle()
    val cable by ShareManager.cableLook.collectAsStateWithLifecycle(initialValue = null)
    val back = if (!running) null else stringResource(if (proxy) R.string.update_proxy_back else R.string.update_vpn_back)
    Text(
        listOfNotNull(before, stringResource(R.string.update_closes), back).joinToString(" "),
        style = if (main) Type.body else Type.sub, color = if (main) Csq.colors.text else Csq.colors.muted,
    )
    if (sharing !is ShareState.Off || cable == CableLook.Vpn) Text(stringResource(R.string.update_share_off), style = Type.sub, color = Csq.colors.warn)
}

@Composable
private fun Allow(later: () -> Unit, page: () -> Unit) {
    val context = LocalContext.current
    UpdateFrame(
        stringResource(R.string.update_allow_title), later,
        actions = {
            TextBtn(stringResource(R.string.update_page), page)
            Btn(
                stringResource(R.string.update_allow_open),
                {
                    val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
                    // a phone with no such page (some TVs) installs by hand
                    if (runCatching { context.startActivity(settings) }.isFailure) page()
                },
                kind = BtnKind.Primary,
            )
        },
    ) {
        Text(stringResource(R.string.update_allow_text), style = Type.body, color = Csq.colors.text)
        Text(stringResource(R.string.update_allow_then), style = Type.sub, color = Csq.colors.muted)
    }
}

@Composable
private fun Loading(release: AppReleaseInfo, now: UpdateStep.Downloading) {
    val muted = Csq.colors.muted
    val proxy by TunnelManager.proxyShown.collectAsStateWithLifecycle()
    UpdateFrame(
        stringResource(R.string.update_loading, release.version), UpdateRun::hide,
        actions = { TextBtn(stringResource(R.string.update_cancel), UpdateRun::leave) },
    ) {
        Prog(if (now.total > 0) now.done.toFloat() / now.total else 0f)
        if (now.total > 0) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.update_loaded, wholeMegabytes(now.done), wholeMegabytes(now.total)), style = Type.sub, color = muted)
                if (now.vpn) Text(stringResource(if (proxy) R.string.update_through_tunnel else R.string.update_through_vpn), style = Type.sub, color = muted)
            }
        }
        Closes()
    }
}

@Composable
private fun Ready(now: UpdateStep.Ready, later: () -> Unit, start: () -> Unit) {
    UpdateFrame(
        stringResource(R.string.update_ready_title), if (now.waits) UpdateRun::hide else later,
        actions = {
            TextBtn(stringResource(R.string.update_later), later)
            // the work it waits for is under this dialog
            if (now.waits) Btn(stringResource(R.string.update_hide), UpdateRun::hide, WIDE, kind = BtnKind.Primary)
            else Btn(stringResource(R.string.update_install), start, WIDE, kind = BtnKind.Primary)
        },
    ) {
        if (now.waits) Text(stringResource(R.string.update_ready_waits), style = Type.body, color = Csq.colors.text)
        else Closes(main = true)
    }
}

@Composable
private fun Failed(now: UpdateStep.Failed, later: () -> Unit, page: () -> Unit, start: () -> Unit) {
    val again = now.why != UpdateFail.Google && now.why != UpdateFail.OldAndroid
    UpdateFrame(
        stringResource(R.string.update_not_done), later,
        actions = {
            TextBtn(stringResource(R.string.update_page), page)
            if (again) Btn(stringResource(R.string.update_again), start, WIDE, kind = BtnKind.Primary)
        },
    ) {
        Text(stringResource(failLine(now)), style = Type.body, color = Csq.colors.text)
    }
}

private fun failLine(now: UpdateStep.Failed): Int = when (now.why) {
    UpdateFail.Network -> if (now.kept) R.string.update_fail_network_kept else R.string.update_fail_network
    UpdateFail.Damaged -> R.string.update_fail_damaged
    UpdateFail.OldAndroid -> R.string.update_fail_android
    UpdateFail.NoRoom -> R.string.update_fail_room
    UpdateFail.Blocked -> R.string.update_fail_blocked
    UpdateFail.Google -> R.string.update_fail_google
    UpdateFail.Hotspot -> R.string.update_fail_hotspot
    UpdateFail.Refused -> R.string.update_fail_refused
}

private val WIDE = Modifier.defaultMinSize(minWidth = 140.dp)

/** As GitHub and the phone's own settings count them. */
internal fun wholeMegabytes(bytes: Long): Int = ((bytes + 500_000) / 1_000_000).toInt()

/**
 * The day a release was published, as the dialog says it: «28 ноября», with the year when it is not this one; null for
 * none or one that does not read.
 */
internal fun releaseDay(publishedAt: String, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String? {
    val day = runCatching { OffsetDateTime.parse(publishedAt).atZoneSameInstant(zone).toLocalDate() }.getOrNull() ?: return null
    // no-break spaces: «28 ноября» never splits across lines (the review's F3)
    val pattern = if (day.year == today.year) "d\u00A0MMMM" else "d\u00A0MMMM\u00A0yyyy"
    return DateTimeFormatter.ofPattern(pattern, Locale.forLanguageTag("ru")).format(day)
}
