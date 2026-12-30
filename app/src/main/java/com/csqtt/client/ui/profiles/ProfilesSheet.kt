package com.csqtt.client.ui.profiles

import com.csqtt.client.ui.settings.modeText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.FreshRows
import com.csqtt.client.HomeLayout
import com.csqtt.client.ProfileEntry
import com.csqtt.client.ProfileKind
import com.csqtt.client.ProfileOrder
import com.csqtt.client.PingOwner
import com.csqtt.client.ProfileSort
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.SubscriptionMeta
import com.csqtt.client.SubscriptionSync
import com.csqtt.client.TunnelManager
import com.csqtt.client.noticeTime
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.Tab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * «Профили» (the canvas, F-Profiles, F-ProfilesLook): every profile the user has — their own, each subscription's nodes
 * under its heading — to pick from, to put in order and to act on; and the way to add one. An eye at the left of every
 * row says, and changes, whether the profile is on the main screen (the operator, 2026-11-29); inside each card those
 * on it come first. [look]: the sheet was opened from «Туннель» — a tap on a row shows that profile there and picks
 * nothing.
 */
@Composable
internal fun ProfilesSheet(close: () -> Unit, look: Boolean = false) {
    val store = LocalStore.current
    val nav = LocalNav.current
    // null until the store has answered: what the sheet opened with is not an addition
    val loaded by store.profileEntries.collectAsStateWithLifecycle(initialValue = null)
    val entries = loaded.orEmpty()
    val sort by store.profileSort.collectAsStateWithLifecycle(initialValue = ProfileSort.Custom)
    val order by store.profileOrder.collectAsStateWithLifecycle(initialValue = emptyList())
    // the tinted row is the connection, wherever the sheet was opened from
    val active by store.connectionProfile.collectAsStateWithLifecycle(initialValue = -1)
    // Opened from «Туннель», the profile shown there is marked too, in a grey of its own, while it is not the
    // connection (the operator, 2026-11-29: «so that the user sees which one is currently chosen»). Elsewhere a tap
    // picks, and the one tint is the connection's
    val onTunnel by store.activeProfile.collectAsStateWithLifecycle(initialValue = -1)
    val shown = if (look) onTunnel else -1
    val metas by store.subscriptionMeta.collectAsStateWithLifecycle(initialValue = emptyMap())
    // card p3-b9-ping: the lists' one check — started here or on «Главная», its figures and «Отменить» show in both
    val pings by PingOwner.state.collectAsStateWithLifecycle()
    val pinged = remember(entries, pings) { entries.withPings(pings) }
    val listed = remember(pinged, sort, order) { ProfileOrder.listed(pinged, sort, order) }
    // card p3-ping-light (Q3): the sheet's «Пинг» goes through every profile in it
    val ping: @Composable () -> Unit = { PingButton(listed) }
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val layout by store.homeLayout.collectAsStateWithLifecycle(initialValue = SettingsStore.cachedHomeLayout ?: HomeLayout.One)
    val acts = profileActs(look, afterPick = { picked ->
        // «Одно подключение» never names the connection it is on, so a pick made for it is said, once (the operator,
        // 2026-11-27); in the list the tinted row says it. Opened from «Туннель» nothing was picked: its top row shows
        // the profile
        if (!look && layout == HomeLayout.One && nav.tab == Tab.Home) messages.show(context.getString(R.string.home_picked, picked.name))
        close()
    })
    // «Добавить профиль» leaves this sheet open under it (the operator, 2026-11-28: «so that when I add something - I
    // see what I added»): what was added while it stood is brought into sight and marked for a moment
    val fresh = freshRows(loaded)

    val own = listed.filter { it.kind != ProfileKind.Subscription }
    // a subscription's nodes: its heading counts them all
    val subscriptions = remember(entries) { entries.filter { it.kind == ProfileKind.Subscription }.groupBy { it.subscriptionUrl } }
    val sortControl: @Composable () -> Unit = { SortMenu(sort) { picked -> TunnelManager.scope.launch { store.saveProfileSort(picked) } } }

    Sheet(
        onDismiss = close, title = stringResource(R.string.profiles_title),
        // opened from «Туннель», a tap only shows a profile: said before the tap, under the title
        subtitle = if (look) stringResource(R.string.profiles_look) else null,
        messages = LocalOwners.current.messages,
    ) {
        if (own.isNotEmpty()) {
            // «Пинг» and, after it, the round (+) of «Главная» (the operator, 2026-12-17, csqtt 2.6.1 item 7); «Добавить профиль»
            // at the bottom stays. A subscription's heading has no (+): its «Обновить» and settings fill that row already
            Heading(stringResource(R.string.profiles_mine), sortControl) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ping()
                    AddProfileButton()
                }
            }
            ProfileGroup(own, listed, order, sort, active, acts, eye = true, shown = shown, fresh = fresh) { profileSheetLine(it).withPing(it, pings) }
        }
        var first = own.isEmpty()
        for ((url, nodes) in subscriptions) {
            SubscriptionHeading(url, nodes, metas[url], active, if (first) sortControl else null, if (first) ping else null)
            first = false
            val rows = listed.filter { it.kind == ProfileKind.Subscription && it.subscriptionUrl == url }
            if (rows.isNotEmpty()) ProfileGroup(rows, listed, order, sort, active, acts, eye = true, shown = shown, fresh = fresh) { profileSheetLine(it).withPing(it, pings) }
        }
        Btn(
            // this sheet stays open under «Добавить профиль»: after a link, a QR code or a subscription the user is back
            // here, with the new row in sight. «Вручную» and «Установить свой сервер» lead to a tab and close both
            stringResource(R.string.profiles_add), { nav.open(Routes.addProfile()) },
            icon = Icons.plus, modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        // what a press goes through, under the list while it runs (F-HomePing)
        val pingNote = if (pings.running) R.string.ping_idle_note else null
        if (pingNote != null) {
            Text(
                stringResource(pingNote), style = Type.sub, color = Csq.colors.muted, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // true where a tap picks (the operator, 2026-11-29: «it's still true - tapping on a connection does reconnect»)
        if (!look) {
            Text(
                modeText(R.string.profiles_foot, R.string.proxy_profiles_foot), style = Type.sub, color = Csq.colors.muted, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * The profiles that came while the sheet was open ([FreshRows]): marked for [FreshRows.MARK_MS], then no longer. [loaded]
 * is null until the store has answered.
 */
@Composable
private fun freshRows(loaded: List<ProfileEntry>?): Set<Int> {
    var known by remember { mutableStateOf<Set<Int>?>(null) }
    var fresh by remember { mutableStateOf(emptySet<Int>()) }
    val now = remember(loaded) { loaded?.mapTo(HashSet()) { it.index } }
    LaunchedEffect(now) {
        if (now == null) return@LaunchedEffect
        val added = FreshRows.added(known, now)
        known = now
        if (added.isNotEmpty()) fresh = added
    }
    // its own effect: a change of the list while a mark stands must not leave the mark standing for ever
    LaunchedEffect(fresh) {
        if (fresh.isNotEmpty()) {
            delay(FreshRows.MARK_MS)
            fresh = emptySet()
        }
    }
    return fresh
}

@Composable
private fun Heading(
    text: String,
    control: (@Composable () -> Unit)? = null,
    lead: (@Composable () -> Unit)? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth().padding(start = if (lead == null) 4.dp else 0.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        lead?.invoke()
        // The name gives way, never the buttons after it: they are measured first and keep their whole size, and a name
        // too long for what is left ends in «…» (the review's F2: with the eye before it, a longer name or a larger font
        // squeezed «Настройки подписки» out of the row — the only way to the subscription's link, interval and delete)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text, style = Type.section, color = Csq.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() },
            )
            control?.invoke()
        }
        if (actions != null) Row { actions() }
    }
}

/** The tag of a subscription's own eye: the device test finds it where it is drawn (ProfilesSheetTest). */
internal const val SUBSCRIPTION_EYE_TAG = "subscription-eye"

/**
 * A subscription's heading: its own eye, its name, when it was last refreshed and how often, its nodes; «Обновить» and
 * its settings. The eye (the operator, 2026-11-29: «All + an eye on it») is open while a node of it is on the main
 * screen: one tap takes them all off it, and with none on it, puts them all on. The [connection] is always on the main
 * screen, whatever the eye: it stays through the first tap and does not count for the eye's state
 * ([ProfileOrder.subscriptionOnMain]).
 */
@Composable
private fun SubscriptionHeading(
    url: String,
    nodes: List<ProfileEntry>,
    meta: SubscriptionMeta?,
    connection: Int,
    sortControl: (@Composable () -> Unit)?,
    ping: (@Composable () -> Unit)? = null,
) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val messages = LocalOwners.current.messages
    val colors = Csq.colors
    val title = meta?.title?.takeIf { it.isNotBlank() } ?: nodes.firstOrNull()?.subscriptionTitle.orEmpty()
    var refreshing by remember(url) { mutableStateOf(false) }
    // with no node but the connection the eye has nothing to move: it reads what is so, and a tap says why (the
    // verify's N5)
    val moves = ProfileOrder.subscriptionEyeMoves(nodes, connection)
    val onMain = if (moves) ProfileOrder.subscriptionOnMain(nodes, connection) else nodes.any { !it.hidden }
    val fixed = stringResource(R.string.profile_connection_on_main)
    val eyeLabel = stringResource(R.string.sub_on_main)

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Heading(
            if (title.isEmpty()) stringResource(R.string.profile_subscription) else stringResource(R.string.profile_subscription_named, title),
            sortControl,
            lead = {
                Box(
                    Modifier.size(48.dp).clip(CircleShape)
                        .toggleable(value = onMain, role = Role.Switch) {
                            // on the app's scope: stored whatever becomes of the sheet
                            if (moves) TunnelManager.scope.launch { store.setSubscriptionOnMain(url, onMain = !onMain) }
                            else messages.show(fixed)
                        }
                        .testTag(SUBSCRIPTION_EYE_TAG)
                        .semantics { contentDescription = eyeLabel },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (onMain) Icons.eye else Icons.eyeOff, contentDescription = null, modifier = Modifier.size(18.dp),
                        tint = if (onMain) colors.text else colors.faint.copy(alpha = 0.6f),
                    )
                }
            },
        ) {
            ping?.invoke()
            IconBtn(
                Icons.refresh,
                stringResource(if (refreshing) R.string.sub_refreshing else R.string.sub_refresh),
                {
                    if (!refreshing) {
                        refreshing = true
                        // on the app's scope: a refresh that was asked for ends, and its outcome is kept, whatever
                        // becomes of the sheet
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            val outcome = SubscriptionSync.refresh(store, url)
                            refreshing = false
                            if (outcome.refused != null) nav.open(Routes.subCert(url)) else messages.show(outcome.message)
                        }
                    }
                },
                small = true, tint = colors.muted, busy = refreshing,
            )
            IconBtn(Icons.pencil, stringResource(R.string.sub_settings), { nav.open(Routes.subEdit(url)) }, small = true, tint = colors.muted)
        }
        val parts = listOfNotNull(
            subscriptionUpdatedLine(meta),
            subscriptionIntervalLabel(meta?.autoUpdateMinutes ?: 0, inLine = true),
            stringResource(R.string.sub_nodes_count, nodes.size),
        )
        Text(parts.joinToString(" · "), style = Type.sub, color = colors.muted, modifier = Modifier.padding(horizontal = 4.dp))
        // the last refresh failed: said here, with the way out when it is the certificate that changed
        if (meta != null && meta.lastError.isNotEmpty()) {
            Text(
                if (meta.refused != null) stringResource(R.string.sub_cert_changed_line) else stringResource(R.string.sub_not_refreshed, meta.lastError),
                style = Type.sub, color = colors.danger, modifier = Modifier.padding(horizontal = 4.dp),
            )
            // under the line, not beside it: on a narrow screen with a large font the two do not fit side by side
            if (meta.refused != null) TextBtn(stringResource(R.string.sub_cert_review), { nav.open(Routes.subCert(url)) })
        }
    }
}

/** «Обновлена 20:21», «Обновлена 25.11 20:21», or that it never was. */
@Composable
internal fun subscriptionUpdatedLine(meta: SubscriptionMeta?): String {
    val at = meta?.lastUpdatedAt ?: 0L
    return if (at > 0L) stringResource(R.string.sub_updated_at, remember(at) { noticeTime(at) }) else stringResource(R.string.sub_never_updated)
}

/** The refresh intervals a subscription can be set to (the canvas, F-SubEdit), in minutes; 0 is off. */
internal val SubscriptionIntervals = listOf(15, 30, 60, 180, 360, 720, 1440, 0)

/** How often a subscription refreshes, as its settings name it; [inLine], as its heading's line says it. */
@Composable
internal fun subscriptionIntervalLabel(minutes: Int, inLine: Boolean = false): String = when (minutes) {
    0 -> stringResource(if (inLine) R.string.sub_interval_off_line else R.string.sub_interval_off)
    15 -> stringResource(R.string.sub_interval_15m)
    30 -> stringResource(R.string.sub_interval_30m)
    60 -> stringResource(R.string.sub_interval_1h)
    180 -> stringResource(R.string.sub_interval_3h)
    360 -> stringResource(R.string.sub_interval_6h)
    720 -> stringResource(R.string.sub_interval_12h)
    1440 -> stringResource(R.string.sub_interval_1d)
    // a value another build stored
    else -> stringResource(R.string.sub_interval_minutes, minutes)
}
