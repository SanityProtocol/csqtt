package com.csqtt.client.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.MessageTimes
import com.csqtt.client.ProfileMessage
import com.csqtt.client.R
import com.csqtt.client.ServerMessageNotice
import com.csqtt.client.TunnelManager
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.launch

/** S9: «Хельсинки · сегодня 19:30 · до 2 декабря» — whose, when it came (or was edited), until when. */
internal fun messageMeta(shown: ProfileMessage, nowMs: Long = System.currentTimeMillis()): String =
    listOf(shown.name, MessageTimes.came(shown.message, nowMs), MessageTimes.until(shown.message, nowMs)).joinToString(" · ")

/** S9 (card p3-b8-notices; F-HomeMessage): the list layout's card of a server's message. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessageCard(shown: ProfileMessage, openAll: () -> Unit, read: () -> Unit) {
    val colors = Csq.colors
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, colors.accent, Shape.card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.message, contentDescription = null, modifier = Modifier.size(22.dp), tint = colors.accentText)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.messages_home_title), style = Type.bodyStrong, color = colors.text)
                Text(messageMeta(shown), style = Type.sub, color = colors.muted)
            }
        }
        Text(shown.message.text, style = Type.body, color = colors.text)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextBtn(stringResource(R.string.messages_home_all), openAll)
            Btn(stringResource(R.string.messages_home_read), read, kind = BtnKind.Tonal, small = true)
        }
    }
}

/**
 * S9: the header's way to the list, on «Главная» beside the layout's switch — there while any message is stored, read or
 * not (the operator, 2026-12-16, Q1: «B. But only if there are messages - read or unread»), its dot while one is new.
 */
@Composable
internal fun HomeMessagesButton() {
    val store = LocalStore.current
    val nav = LocalNav.current
    val messages by store.serverMessages.collectAsStateWithLifecycle(initialValue = emptyList())
    if (messages.isEmpty()) return
    val unread = messages.count { !it.message.read }
    val description = if (unread > 0) {
        pluralStringResource(R.plurals.messages_header_unread, unread, unread)
    } else {
        stringResource(R.string.messages_header)
    }
    Box {
        IconBtn(Icons.message, description, { nav.open(Routes.messages()) })
        if (unread > 0) {
            val colors = Csq.colors
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 10.dp).size(10.dp).clip(CircleShape)
                    .background(colors.bg).padding(1.5.dp).clip(CircleShape).background(colors.accent),
            )
        }
    }
}

/**
 * S9 (F-Messages): «Сообщения от сервера» — every live message of every profile, newest first, each with its profile's
 * name and whether it was new when the list opened. Opening it reads them all (on the app's scope, so the mark is kept
 * even if the sheet goes the same moment) and takes the notification away. The words can be selected and copied; links
 * in them are plain text.
 */
@Composable
internal fun MessagesSheet(close: () -> Unit) {
    val store = LocalStore.current
    val context = LocalContext.current
    val colors = Csq.colors
    val all by store.serverMessages.collectAsStateWithLifecycle(initialValue = null)
    // the messages that were new when the list opened, by «id|rev|text»: kept through a recreate, so «новое» stays on them
    var newAtOpening by rememberSaveable { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(all) {
        val read = all ?: return@LaunchedEffect
        if (newAtOpening == null) {
            newAtOpening = read.filter { !it.message.read }.map(::messageKey)
            TunnelManager.scope.launch {
                store.markServerMessagesRead()
                ServerMessageNotice.cancel(context.applicationContext)
            }
        }
    }
    Sheet(close, stringResource(R.string.messages_title)) {
        val list = all.orEmpty()
        if (all != null && list.isEmpty()) {
            Text(stringResource(R.string.messages_none), style = Type.body, color = colors.muted)
        }
        list.forEach { shown ->
            Card(gap = 4.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(shown.name, style = Type.bodyStrong, color = colors.text, modifier = Modifier.weight(1f).semantics { heading() })
                    // new when the list opened, or come while it is open (still unread: «Главная» shows it after; F10)
                    val fresh = newAtOpening?.contains(messageKey(shown)) == true || !shown.message.read
                    Chip(
                        stringResource(if (fresh) R.string.messages_new else R.string.messages_read),
                        kind = if (fresh) ChipKind.Accent else ChipKind.Muted,
                        small = true,
                    )
                }
                Text(
                    listOf(MessageTimes.came(shown.message, System.currentTimeMillis()), MessageTimes.until(shown.message, System.currentTimeMillis()))
                        .joinToString(" · "),
                    style = Type.sub, color = colors.muted,
                )
                SelectionContainer { Text(shown.message.text, style = Type.body, color = colors.text) }
            }
        }
        Text(
            stringResource(R.string.messages_links_note), style = Type.sub, color = colors.muted, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextBtn(stringResource(R.string.messages_close), close)
        }
    }
}

private fun messageKey(shown: ProfileMessage) = "${shown.message.id}|${shown.message.rev}|${shown.message.text.hashCode()}"
