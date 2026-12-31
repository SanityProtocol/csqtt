package com.csqtt.client.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.AppUpdates
import com.csqtt.client.BuildConfig
import com.csqtt.client.CsqttConstants
import com.csqtt.client.R
import com.csqtt.client.ShareManager
import com.csqtt.client.TunnelManager
import com.csqtt.client.WifiRules
import com.csqtt.client.WifiUnknown
import com.csqtt.client.isNewerVersion
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.ScreenFrame
import com.csqtt.client.ui.components.Select
import com.csqtt.client.ui.components.SettingRow
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.share.ShareAsk
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.InfoTopic
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * «Настройки» (P3 B6a-2; boards F-Settings, F-SettingsDark): the shell's screen, opened by the header's gear on every tab.
 * «Вид», «Работа в фоне», «Обновления», «Данные» (B6a-3) and «О приложении» (B6b-1). What a row stores is stored at once.
 */
@Composable
internal fun SettingsScreen(close: () -> Unit) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val owners = LocalOwners.current
    val context = LocalContext.current
    // null until the store has answered: nothing is drawn from a default (§4.2 rule 3)
    val theme by store.themeMode.collectAsStateWithLifecycle(initialValue = null)
    val wifi by store.wifiRules.collectAsStateWithLifecycle(initialValue = null)
    val afterRestart by store.connectAfterRestart.collectAsStateWithLifecycle(initialValue = null)
    val interval by store.updateCheckIntervalHours.collectAsStateWithLifecycle(initialValue = null)
    val latest by store.updateLatestVersion.collectAsStateWithLifecycle(initialValue = "")
    // null until the store has answered: no «Ещё не проверяли» drawn from a default (§4.2 rule 3; the review's F8)
    val checkedAt by store.updateLastCheckAt.collectAsStateWithLifecycle(initialValue = null)
    val failed by store.updateLastError.collectAsStateWithLifecycle(initialValue = "")
    val checking by AppUpdates.checking.collectAsStateWithLifecycle()
    val local = remember { BuildConfig.VERSION_NAME.removePrefix("v") }

    ScreenFrame(stringResource(R.string.settings_title), onBack = close) {
        Section(stringResource(R.string.settings_look))
        Card(gap = 0.dp) {
            SettingRow(stringResource(R.string.settings_theme)) {
                theme?.let { mode ->
                    Select(
                        mode,
                        listOf(
                            CsqttConstants.Theme.MODE_SYSTEM to stringResource(R.string.settings_theme_system),
                            CsqttConstants.Theme.MODE_LIGHT to stringResource(R.string.settings_theme_light),
                            CsqttConstants.Theme.MODE_DARK to stringResource(R.string.settings_theme_dark),
                        ),
                        { picked -> TunnelManager.scope.launch { store.saveThemeMode(picked) } },
                        stringResource(R.string.settings_theme),
                    )
                }
            }
        }

        Section(stringResource(R.string.proxy_section))
        Card(gap = 0.dp) { ProxyRows() }

        if (ShareManager.supported) {
            Section(stringResource(R.string.share_section))
            Card(gap = 0.dp) { ShareRow() }
        }

        Section(stringResource(R.string.settings_background))
        Card(flush = true) {
            wifi?.let { rules ->
                WifiRow(rules, onOpen = { nav.open(Routes.wifiRules()) }, onInfo = { nav.open(Routes.info(InfoTopic.WIFI)) })
            }
            afterRestart?.let { on ->
                HorizontalDivider(color = Csq.colors.lineSoft)
                SwitchRow(
                    stringResource(R.string.settings_after_restart),
                    checked = on,
                    onChange = { asked -> TunnelManager.scope.launch { store.saveConnectAfterRestart(asked) } },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    sub = stringResource(R.string.settings_after_restart_sub),
                )
            }
        }

        Section(stringResource(R.string.settings_updates))
        Card(gap = 0.dp) {
            interval?.let { hours ->
                SwitchRow(
                    stringResource(R.string.settings_updates_auto),
                    checked = hours != CsqttConstants.Update.CHECK_NEVER,
                    onChange = { on ->
                        val stored = if (on) CsqttConstants.Update.DEFAULT_CHECK_INTERVAL_HOURS else CsqttConstants.Update.CHECK_NEVER
                        // on the app's scope: asked for, it is stored whatever becomes of the screen (the review's F8)
                        TunnelManager.scope.launch { store.saveUpdateCheckIntervalHours(stored) }
                    },
                    sub = checkedAt?.let { updateResult(local, latest, failed, it) },
                )
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                checkedAt?.let { at ->
                    Text(
                        if (at > 0) checkedLine(at) else stringResource(R.string.settings_updates_never),
                        style = Type.sub, color = Csq.colors.muted, modifier = Modifier.weight(1f, fill = false),
                    )
                }
                TextBtn(
                    stringResource(if (checking) R.string.settings_updates_checking else R.string.settings_updates_check),
                    // a tap while one runs starts nothing: the check runs once at a time (AppUpdates.checkNow)
                    { AppUpdates.checkNow(context, store, "v$local") { answer -> owners.messages.show(answer) } },
                )
            }
        }

        // F-Settings: «Данные» after «Обновления» (the review's F11)
        Section(stringResource(R.string.settings_data))
        Card(flush = true) {
            Cell(
                stringResource(R.string.backup_row), onClick = { nav.open(Routes.backup()) },
                leading = { Icon(Icons.upDown, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted) },
                trailing = { Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted) },
            )
        }

        // F-Settings: «О приложении» last (B6b-1); the version in its first row is the build's own
        Section(stringResource(R.string.settings_about_section))
        Card(flush = true) {
            NavCell(Icons.info, stringResource(R.string.whats_new_row, local)) { nav.open(Routes.whatsNew()) }
            NavCell(Icons.users, stringResource(R.string.about_row), divided = true) { nav.open(Routes.about()) }
            NavCell(Icons.gauge, stringResource(R.string.monitor_row), divided = true) { nav.open(Routes.monitor()) }
        }
    }
}

/** «Раздать VPN»: whether it is offered; on a phone that was set up, switching it off says what stays behind. */
@Composable
private fun ShareRow() {
    val store = LocalStore.current
    val nav = LocalNav.current
    val offered by store.shareEnabled.collectAsStateWithLifecycle(initialValue = null)
    val setUp by store.shareKeyKept.collectAsStateWithLifecycle(initialValue = false)
    val proxy by store.proxyMode.collectAsStateWithLifecycle(initialValue = null)
    if (proxy == null) return
    offered?.let { stored ->
        // «Только прокси» leaves no VPN to share: the stored choice comes back with the VPN
        val on = stored && proxy == false
        SwitchRow(
            stringResource(R.string.share_title),
            checked = on,
            onChange = { asked ->
                // on the app's scope: what it takes back from the phone is taken back whatever becomes of the screen
                TunnelManager.scope.launch { ShareManager.enable(asked) }
                if (!asked && setUp) ShareAsk.off(ShareManager.usbDebugging)?.let { nav.open(Routes.shareAsk(it)) }
            },
            sub = stringResource(if (proxy == true) R.string.proxy_share_off else if (on) R.string.share_row_on else R.string.share_row_off),
            enabled = proxy == false, dim = proxy == true,
            onInfo = { nav.open(Routes.info(InfoTopic.SHARE)) },
        )
    }
}

@Composable
private fun NavCell(icon: ImageVector, title: String, divided: Boolean = false, onClick: () -> Unit) {
    Cell(
        title, onClick = onClick, divided = divided,
        leading = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted) },
        trailing = { Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted) },
    )
}

@Composable
private fun Section(text: String) {
    Text(
        text, style = Type.section, color = Csq.colors.muted,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp).semantics { heading() },
    )
}

/**
 * «Автопауза при Wi-Fi»: what it does now in one line, a «?», and the way into its sheet. The line sits right under the title
 * with as much space above as below (the operator, 2026-12-11, «A»): the «?» keeps its 48 dp touch box, drawn over the title
 * line instead of making it 48 dp tall — a tap on the line right under the «?» opens the explanation, the stated trade-off.
 */
@Composable
private fun WifiRow(rules: WifiRules, onOpen: () -> Unit, onInfo: () -> Unit) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.wifi_title), style = Type.body, color = colors.text, modifier = Modifier.weight(1f, fill = false))
                IconBtn(Icons.help, stringResource(R.string.setting_about, stringResource(R.string.wifi_title)), onInfo, small = true, tint = colors.faint,
                    modifier = Modifier.overTheLine())
            }
            Text(wifiLine(rules), style = Type.sub, color = colors.muted)
        }
        Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
    }
}

/** No height in its row: the content measured whole and centred on the row's middle, so a box taller than the text overhangs it. */
private fun Modifier.overTheLine(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    layout(placeable.width, 0) { placeable.place(0, -placeable.height / 2) }
}

/** The row's line: off; every Wi-Fi pauses (nothing is let through); else the two lists' counts (the board's). */
@Composable
private fun wifiLine(rules: WifiRules): String = when {
    !rules.enabled -> stringResource(R.string.wifi_line_off)
    rules.unknown == WifiUnknown.Pause && rules.noPause.isEmpty() -> stringResource(R.string.wifi_line_any)
    else -> stringResource(
        R.string.wifi_line_lists,
        pluralText(R.plurals.wifi_networks, rules.pause.size),
        rules.noPause.size,
    )
}

/** What «Проверять автоматически» says of the last check. */
internal sealed interface UpdateLine {
    data class Newer(val version: String) : UpdateLine
    data object Failed : UpdateLine
    data object Latest : UpdateLine
}

/**
 * The last check's result, as the store keeps it: none before a first check; a newer release known; else whether the last
 * check failed — a failed check keeps the version found before it, so the error comes before «последняя версия» (the
 * review's F2 of B6a-2).
 */
internal fun updateLine(local: String, latest: String, failed: String, checkedAt: Long): UpdateLine? = when {
    checkedAt == 0L -> null
    latest.isNotBlank() && isNewerVersion("v$local", latest) -> UpdateLine.Newer(latest.removePrefix("v"))
    failed.isNotBlank() -> UpdateLine.Failed
    else -> UpdateLine.Latest
}

@Composable
private fun updateResult(local: String, latest: String, failed: String, checkedAt: Long): String? =
    when (val line = updateLine(local, latest, failed, checkedAt)) {
        null -> null
        is UpdateLine.Newer -> stringResource(R.string.settings_updates_newer, line.version)
        UpdateLine.Failed -> stringResource(R.string.settings_updates_failed)
        UpdateLine.Latest -> stringResource(R.string.settings_updates_latest, local)
    }

/** «Проверено в 20:40», or with its day when it was not today. */
@Composable
private fun checkedLine(atMs: Long): String {
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val time = DateTimeFormatter.ofPattern("HH:mm").format(at)
    return if (at.toLocalDate() == LocalDate.now(zone)) {
        stringResource(R.string.settings_updates_checked_today, time)
    } else {
        stringResource(R.string.settings_updates_checked_day, DateTimeFormatter.ofPattern("dd.MM").format(at), time)
    }
}
