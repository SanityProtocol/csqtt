package com.csqtt.client.ui.settings

import androidx.compose.runtime.remember
import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.Messages
import com.csqtt.client.ProxyAccess
import com.csqtt.client.ProxyMode
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.copySensitive
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** [vpn]'s words, or [proxy]'s while csqtt is no VPN of the phone ([TunnelManager.proxyShown]). */
@Composable
internal fun modeText(@StringRes vpn: Int, @StringRes proxy: Int): String {
    val shown by TunnelManager.proxyShown.collectAsStateWithLifecycle()
    return stringResource(if (shown) proxy else vpn)
}

/** The same outside a composition: a message made at a tap. */
internal fun Context.modeText(@StringRes vpn: Int, @StringRes proxy: Int): String =
    getString(if (TunnelManager.proxyShown.value) proxy else vpn)

/** «Скопировать всё»: address, port, login and password in one line, marked sensitive. */
internal fun copyProxy(context: Context, store: SettingsStore, messages: Messages) {
    TunnelManager.scope.launch(Dispatchers.Main) {
        val access = store.proxyAccess()?.takeIf { it.password.isNotEmpty() } ?: return@launch
        if (context.copySensitive("CSQTT", ProxyMode.line(access))) messages.show(context.getString(R.string.backup_copied))
    }
}

/** «Только прокси» of «Настройки»: the switch, and with it on what another app is told. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProxyRows() {
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    val colors = Csq.colors
    // false until the store has answered: nothing is drawn from a default (§4.2 rule 3)
    val read by remember(store) { store.proxyNow.map { true to it } }.collectAsStateWithLifecycle(initialValue = false to null)
    val front by TunnelManager.front.collectAsStateWithLifecycle()
    val (known, access) = read
    if (!known) return
    val on = access != null
    val running = front?.let { it.proxy != null }
    SwitchRow(
        stringResource(R.string.proxy_title),
        checked = on,
        onChange = { asked -> TunnelManager.scope.launch { store.saveProxyMode(asked) } },
        sub = stringResource(if (on) R.string.proxy_row_on else R.string.proxy_row_off),
        onInfo = { nav.open(Routes.proxyInfo()) },
        // the bar of changes that wait is on the tabs only
        note = if (running == null || running == on) null else stringResource(if (on) R.string.proxy_now_vpn else R.string.proxy_now_proxy),
    )
    if (access == null) return
    val readable = access.password.isNotEmpty()
    Column(Modifier.padding(top = 4.dp)) {
        AccessRow(stringResource(R.string.proxy_host), ProxyMode.HOST)
        AccessRow(stringResource(R.string.proxy_port), access.port.toString())
        AccessRow(stringResource(R.string.proxy_login), ProxyMode.LOGIN)
        AccessRow(stringResource(R.string.proxy_password), access.password, unread = !readable)
    }
    Text(stringResource(R.string.proxy_seen), style = Type.sub, color = colors.muted, modifier = Modifier.padding(top = 8.dp))
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TextBtn(stringResource(R.string.proxy_new_password), { nav.open(Routes.proxyPassword()) })
        Btn(stringResource(R.string.proxy_copy_all), { copyProxy(context, store, messages) }, kind = BtnKind.Primary, small = true, enabled = readable)
    }
    HorizontalDivider(color = colors.lineSoft)
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp).clickable(role = Role.Button) { nav.open(Routes.proxyGuide()) }.padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.info, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
        Text(stringResource(R.string.proxy_guide_title), style = Type.body, color = colors.text, modifier = Modifier.weight(1f))
        Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
    }
}

@Composable
private fun AccessRow(label: String, value: String, unread: Boolean = false) {
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    val colors = Csq.colors
    val copied = stringResource(R.string.backup_copied)
    HorizontalDivider(color = colors.lineSoft)
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Type.fact, color = colors.muted, modifier = Modifier.widthIn(min = 74.dp))
        Text(
            if (unread) stringResource(R.string.proxy_password_unread) else value,
            style = Type.bodyStrong, color = if (unread) colors.danger else colors.text, modifier = Modifier.weight(1f),
        )
        if (!unread) {
            IconBtn(
                Icons.copy, stringResource(R.string.proxy_copy, label), { if (context.copySensitive("CSQTT", value)) messages.show(copied) },
                small = true,
            )
        }
    }
}

/** «?» of «Только прокси». */
@Composable
internal fun ProxyInfoSheet(close: () -> Unit) {
    Sheet(close, title = stringResource(R.string.proxy_title)) {
        for (text in listOf(R.string.info_proxy, R.string.info_proxy_guard, R.string.info_proxy_password, R.string.info_proxy_restart)) {
            Text(stringResource(text), style = Type.fact, color = Csq.colors.text)
        }
    }
}

/** «Как настроить другое приложение»: from «Настройки», «Главная» and the notification. */
@Composable
internal fun ProxyGuideSheet(close: () -> Unit) {
    val context = LocalContext.current
    val store = LocalStore.current
    val messages = LocalOwners.current.messages
    Sheet(close, title = stringResource(R.string.proxy_guide_title)) {
        GuideStep(1, R.string.proxy_guide_1, R.string.proxy_guide_1_text) {
            Btn(
                stringResource(R.string.proxy_guide_copy), { copyProxy(context, store, messages) }, Modifier.padding(top = 8.dp),
                kind = BtnKind.Primary, small = true,
            )
        }
        GuideStep(2, R.string.proxy_guide_2, R.string.proxy_guide_2_text)
        GuideStep(3, R.string.proxy_guide_3, R.string.proxy_guide_3_text)
        GuideStep(4, R.string.proxy_guide_4, R.string.proxy_guide_4_text)
        HorizontalDivider(color = Csq.colors.lineSoft)
        Text(stringResource(R.string.proxy_guide_foot), style = Type.sub, color = Csq.colors.muted)
    }
}

@Composable
private fun GuideStep(number: Int, @StringRes title: Int, @StringRes text: Int, more: @Composable () -> Unit = {}) {
    val colors = Csq.colors
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.defaultMinSize(24.dp, 24.dp).background(colors.raised, CircleShape), contentAlignment = Alignment.Center) {
            Text(number.toString(), style = Type.chip, color = colors.text)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = Type.bodyStrong, color = colors.text)
            Text(stringResource(text), style = Type.sub, color = colors.text)
            more()
        }
    }
}

/** «Создать новый пароль?» */
@Composable
internal fun ProxyPasswordDialog(close: () -> Unit) {
    val store = LocalStore.current
    DialogFrame(
        title = stringResource(R.string.proxy_new_password_title), onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            TextBtn(stringResource(R.string.proxy_create), {
                TunnelManager.scope.launch { ProxyMode.change(store) }
                close()
            })
        },
    ) { Text(stringResource(R.string.proxy_new_password_text), style = Type.fact, color = Csq.colors.text) }
}
