package com.csqtt.client.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.WifiRules
import com.csqtt.client.WifiUnknown
import com.csqtt.client.connectedWifiName
import com.csqtt.client.normalizeWifiSsid
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Select
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers

/**
 * «Автопауза при Wi-Fi» (P3 B6a-2; board F-WifiRules; §1.7): the switch, «Неизвестные сети», the network the phone is on
 * when it is in neither list, the two lists with a move and a delete each, «Добавить вручную», and what Android needs
 * before it gives a network's name. Over «Настройки». Every change is stored at once, on the app's scope.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WifiRulesSheet(close: () -> Unit) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val stored by store.wifiRules.collectAsStateWithLifecycle(initialValue = null)
    val access = rememberWifiNameAccess()
    val current = rememberCurrentWifi(access.ok, stored?.enabled == true)
    val colors = Csq.colors
    // a change that makes a name decide something asks Android for it at once, as B5f2's list rule did — only that change:
    // a move or a delete while names already decide asks nothing (the review's F5; the card says what is missing)
    fun change(after: WifiRules, write: suspend SettingsStore.() -> Unit) {
        val before = stored
        TunnelManager.scope.launch { store.write() }
        if (after.needsNames && before?.needsNames != true && !access.ok) access.request()
    }
    Sheet(close, title = stringResource(R.string.wifi_title)) {
        val rules = stored ?: return@Sheet
        SwitchRow(
            stringResource(R.string.wifi_title), rules.enabled,
            { on -> change(rules.copy(enabled = on)) { saveAutoPauseOnWifi(on) } },
            sub = modeText(R.string.wifi_switch_sub, R.string.proxy_wifi_switch_sub),
        )
        if (!rules.enabled) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextBtn(stringResource(R.string.action_done), close) }
            return@Sheet
        }
        Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(stringResource(R.string.wifi_unknown), style = Type.body, color = colors.text)
                Text(
                    if (rules.unknown == WifiUnknown.NoPause) modeText(R.string.wifi_unknown_no_pause_sub, R.string.proxy_wifi_no_pause_sub)
                    else stringResource(unknownSub(rules.unknown)),
                    style = Type.sub, color = colors.muted)
            }
            Select(
                rules.unknown,
                listOf(
                    WifiUnknown.Ask to stringResource(R.string.wifi_unknown_ask),
                    WifiUnknown.Pause to stringResource(R.string.wifi_unknown_pause),
                    WifiUnknown.NoPause to stringResource(R.string.wifi_unknown_no_pause),
                ),
                { picked -> change(rules.copy(unknown = picked)) { saveWifiUnknown(picked) } },
                stringResource(R.string.wifi_unknown),
            )
        }
        if (rules.needsNames && !access.ok) LocationCard(access)
        val name = current
        if (name != null && name !in rules.pause && name !in rules.noPause) {
            Section(stringResource(R.string.wifi_current))
            Card(gap = 8.dp) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(name, style = Type.bodyStrong, color = colors.text)
                    Chip(stringResource(R.string.wifi_current_here), kind = ChipKind.Accent, small = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Btn(stringResource(R.string.home_wifi_no_pause), { change(put(rules, name, false)) { putWifiNetwork(name, false) } }, Modifier.weight(1f), small = true)
                    Btn(stringResource(R.string.home_wifi_pause), { change(put(rules, name, true)) { putWifiNetwork(name, true) } }, Modifier.weight(1f), kind = BtnKind.Primary, small = true)
                }
            }
        }
        for (pause in listOf(true, false)) {
            val names = (if (pause) rules.pause else rules.noPause).sortedWith(String.CASE_INSENSITIVE_ORDER)
            Section(stringResource(if (pause) R.string.wifi_list_pause else R.string.wifi_list_no_pause))
            if (names.isEmpty()) {
                Text(stringResource(R.string.wifi_list_empty), style = Type.sub, color = colors.muted, modifier = Modifier.padding(horizontal = 4.dp))
            } else {
                Card(flush = true, gap = 0.dp) {
                    for (network in names) {
                        NetworkRow(
                            network, movesTo = stringResource(if (pause) R.string.wifi_move_no_pause else R.string.wifi_move_pause),
                            onMove = { change(put(rules, network, !pause)) { putWifiNetwork(network, !pause) } },
                            onDelete = { change(forget(rules, network)) { forgetWifiNetwork(network) } },
                        )
                    }
                }
            }
        }
        Btn(stringResource(R.string.wifi_add), { nav.open(Routes.wifiAdd()) }, small = true, icon = Icons.plus)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextBtn(stringResource(R.string.action_done), close) }
    }
}

private fun unknownSub(unknown: WifiUnknown) = when (unknown) {
    WifiUnknown.Ask -> R.string.wifi_unknown_ask_sub
    WifiUnknown.Pause -> R.string.wifi_unknown_pause_sub
    WifiUnknown.NoPause -> R.string.wifi_unknown_no_pause_sub
}

/** What [SettingsStore.putWifi] makes of [rules]: for asking Android in the same tap, before the store has answered. */
private fun put(rules: WifiRules, name: String, pause: Boolean) =
    if (pause) rules.copy(pause = rules.pause + name, noPause = rules.noPause - name) else rules.copy(pause = rules.pause - name, noPause = rules.noPause + name)

private fun forget(rules: WifiRules, name: String) = rules.copy(pause = rules.pause - name, noPause = rules.noPause - name)

@Composable
private fun Section(text: String) {
    Text(text, style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp, top = 4.dp).semantics { heading() })
}

@Composable
private fun NetworkRow(name: String, movesTo: String, onMove: () -> Unit, onDelete: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp).padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, style = Type.body, color = Csq.colors.text, modifier = Modifier.weight(1f))
        TextBtn(movesTo, onMove)
        IconBtn(Icons.trash, stringResource(R.string.wifi_delete, name), onDelete, small = true, tint = Csq.colors.muted)
    }
}

/** Android gives no network's name: why, and the one action that fixes it (B5f2's line, as the board's card). */
@Composable
private fun LocationCard(access: WifiNameAccess) {
    val colors = Csq.colors
    Card(gap = 8.dp) {
        Text(stringResource(R.string.wifi_location_title), style = Type.bodyStrong, color = colors.text)
        Text(stringResource(R.string.wifi_location_text), style = Type.sub, color = colors.muted)
        access.fixLabel?.let { Btn(it, access.fix, kind = BtnKind.Primary, small = true) }
    }
}

/**
 * The name of the Wi-Fi the phone is on, while the switch is on (off, nothing is read: Android notes a read as a location
 * access — the review's F4): read off the main thread when the sheet is shown, at each return to it (a grant, the
 * location settings) and every few seconds while it stays open (the phone may join another network meanwhile). With
 * precise location only; null without it or off Wi-Fi.
 */
@Composable
private fun rememberCurrentWifi(accessOk: Boolean, enabled: Boolean): String? {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val name by produceState<String?>(null, accessOk, enabled, lifecycle) {
        if (!enabled) {
            value = null
            return@produceState
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                value = withContext(Dispatchers.IO) { connectedWifiName(context) }
                delay(CURRENT_WIFI_READ_MS)
            }
        }
    }
    return name
}

private const val CURRENT_WIFI_READ_MS = 5_000L

/** «Добавить вручную»: a network's name, into one list or the other. */
@Composable
internal fun WifiAddDialog(close: () -> Unit) {
    val store = LocalStore.current
    val stored by store.wifiRules.collectAsStateWithLifecycle(initialValue = null)
    val access = rememberWifiNameAccess()
    var draft by rememberSaveable { mutableStateOf("") }
    val name = normalizeWifiSsid(draft)
    val add = { pause: Boolean ->
        if (name != null) {
            TunnelManager.scope.launch { store.putWifiNetwork(name, pause) }
            // a first network that decides something asks for precise location, as the sheet's own changes do (the
            // review's F5)
            val before = stored
            val after = before?.let { put(it, name, pause) }
            if (after != null && after.needsNames && !before.needsNames && !access.ok) access.request()
            close()
        }
    }
    DialogFrame(
        stringResource(R.string.wifi_add_title), close,
        actions = {
            Btn(stringResource(R.string.home_wifi_no_pause), { add(false) }, enabled = name != null, small = true)
            Btn(stringResource(R.string.home_wifi_pause), { add(true) }, kind = BtnKind.Primary, enabled = name != null, small = true)
        },
    ) {
        Field(stringResource(R.string.wifi_add_name), draft, { draft = it })
    }
}
