package com.csqtt.client.ui.share

import androidx.annotation.StringRes
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CableLook
import com.csqtt.client.R
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareNet
import com.csqtt.client.ShareNews
import com.csqtt.client.SharePages
import com.csqtt.client.ShareState
import com.csqtt.client.TunnelManager
import com.csqtt.client.TypedNet
import com.csqtt.client.copySensitive
import com.csqtt.client.phoneNet
import com.csqtt.client.sharePasswordFits
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.SecretField
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.client.ui.shell.Tab
import com.csqtt.client.wifiQrText
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.ByteMatrix
import com.google.zxing.qrcode.encoder.Encoder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val PASSWORD_DRAFT = "share-net:password"

/** «Раздать VPN»: who is on, how to get on, and the sharing's own settings. A long tap on the icon opens it. */
@Composable
internal fun ShareSheet(close: () -> Unit) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    val state by ShareManager.state.collectAsStateWithLifecycle()
    val stops by store.shareStopWhenIdle.collectAsStateWithLifecycle(initialValue = null)
    // null until the store has answered, which is not «none was typed»
    val typed by remember(store) { store.shareNet }.collectAsStateWithLifecycle(initialValue = null)
    val cable by ShareManager.cableLook.collectAsStateWithLifecycle(initialValue = null)
    val netCopied = stringResource(R.string.share_net_copied)
    val passwordCopied = stringResource(R.string.share_password_copied)
    val scope = rememberCoroutineScope()
    var turning by remember { mutableStateOf<Job?>(null) }
    val leave = {
        SecretDrafts.clear(PASSWORD_DRAFT)
        close()
    }
    Sheet(onDismiss = leave, title = stringResource(R.string.share_title), subtitle = shareSubtitle(state)) {
        ShareSheetBody(
            state, typed, stops, cable,
            ShareSheetActs(
                stops = { on -> TunnelManager.scope.launch { store.saveShareStopWhenIdle(on) } },
                setting = { SharePages.openHotspot(context) },
                on = {
                    leave()
                    ShareNews.ask.value = true
                    nav.select(Tab.Home)
                },
                off = {
                    ShareManager.off()
                    leave()
                },
                copyName = { if (copyPlain(context, it)) messages.show(netCopied) },
                copyPassword = { if (context.copySensitive("CSQTT", it)) messages.show(passwordCopied) },
                cable = {
                    // a phone that does not let csqtt: its own page has the switch
                    if (turning?.isActive != true) turning = scope.launch { if (!ShareManager.cableOn()) SharePages.openHotspot(context) }
                },
                keep = { net -> TunnelManager.scope.launch { store.saveShareNet(net) } },
            ),
        )
    }
}

private fun copyPlain(context: Context, text: String): Boolean = runCatching {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CSQTT", text))
}.isSuccess

@Composable
internal fun shareSubtitle(state: ShareState): String = when (state) {
    is ShareState.On -> sharedLine(state.devices)
    ShareState.Starting, is ShareState.ByHand -> stringResource(R.string.share_sheet_starting)
    ShareState.Stopping -> stringResource(R.string.share_sheet_stopping)
    is ShareState.Off, is ShareState.Lost -> stringResource(R.string.share_sheet_off)
}

internal class ShareSheetActs(
    val stops: (Boolean) -> Unit = {},
    val setting: () -> Unit = {},
    val on: () -> Unit = {},
    val off: () -> Unit = {},
    val copyName: (String) -> Unit = {},
    val copyPassword: (String) -> Unit = {},
    val keep: (ShareNet) -> Unit = {},
    val cable: () -> Unit = {},
)

@Composable
internal fun ShareSheetBody(state: ShareState, typed: TypedNet?, stops: Boolean?, cable: CableLook?, acts: ShareSheetActs) {
    var fixing by rememberSaveable { mutableStateOf(false) }
    val given = (state as? ShareState.On)?.let(::phoneNet)
    val net = given ?: typed?.net
    if (state is ShareState.On && (given != null || typed != null)) {
        if (net == null || fixing && given == null) {
            TypeNet(net, acts) {
                fixing = false
                acts.keep(it)
            }
        } else {
            QrBlock(net)
            Card(flush = true) {
                NetRow(stringResource(R.string.share_net), net.name, stringResource(R.string.share_copy_net)) { acts.copyName(net.name) }
                if (net.password.isNotEmpty()) {
                    NetRow(stringResource(R.string.share_password), net.password, stringResource(R.string.share_copy_password), mono = true) { acts.copyPassword(net.password) }
                }
            }
        }
    }
    // without the helper nobody counts the devices, and the hotspot is the phone's own to switch
    val alone = state is ShareState.On && state.devices == null
    if (alone) AloneNote()
    if (!alone) stops?.let { SwitchRow(stringResource(R.string.share_idle), it, acts.stops, sub = stringResource(R.string.share_idle_sub)) }
    when {
        state is ShareState.On && given == null && typed?.net != null && !fixing ->
            LinkRow(stringResource(R.string.share_fix), stringResource(R.string.share_fix_sub), Icons.pencil) { fixing = true }
        // the fields' own text has the way there already
        state is ShareState.On && given == null -> Unit
        else -> LinkRow(stringResource(R.string.share_change), stringResource(R.string.share_change_sub), Icons.external, acts.setting)
    }
    cable?.let {
        HorizontalDivider(color = Csq.colors.lineSoft)
        CableRow(it, acts)
    }
    if (state is ShareState.Off) Btn(stringResource(R.string.share_title), acts.on, Modifier.fillMaxWidth(), kind = BtnKind.Primary, icon = Icons.hotspot)
    else Btn(stringResource(R.string.share_stop), acts.off, Modifier.fillMaxWidth(), enabled = state != ShareState.Stopping)
}

@Composable
private fun AloneNote() = Row(
    Modifier.fillMaxWidth().background(Csq.colors.raised, Shape.card).padding(horizontal = 16.dp, vertical = 14.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Icon(Icons.hotspot, contentDescription = null, modifier = Modifier.size(22.dp), tint = Csq.colors.muted)
    Text(stringResource(R.string.share_alone_note), style = Type.fact, color = Csq.colors.text)
}

/** A phone that does not say its hotspot's name and password: they are typed once, and the QR code is there from then on. */
@Composable
private fun TypeNet(kept: ShareNet?, acts: ShareSheetActs, onDone: (ShareNet) -> Unit) {
    var name by rememberSaveable { mutableStateOf(kept?.name.orEmpty()) }
    val password = if (kept != null) SecretDrafts.typed(PASSWORD_DRAFT) ?: kept.password else SecretDrafts[PASSWORD_DRAFT]
    val fits = sharePasswordFits(password)
    val done = {
        if (name.isNotBlank() && fits) {
            // a keyboard puts a space after a word it completed, and the code would name another network
            onDone(ShareNet(name.trim(), password))
            SecretDrafts.clear(PASSWORD_DRAFT)
        }
    }
    Text(stringResource(R.string.share_type_text), style = Type.fact, color = Csq.colors.text)
    TextBtn(stringResource(R.string.share_type_open), acts.setting, Modifier.offset(x = (-12).dp))
    Field(stringResource(R.string.share_net), name, { name = it })
    SecretField(
        stringResource(R.string.share_password), PASSWORD_DRAFT, stored = kept?.password,
        error = if (fits) null else stringResource(R.string.share_type_password_error),
        hint = stringResource(R.string.share_type_password_hint), onDone = done,
    )
    Btn(
        stringResource(R.string.share_type_show), done, Modifier.fillMaxWidth(), kind = BtnKind.Primary, icon = Icons.qr,
        enabled = name.isNotBlank() && fits,
    )
}

@Composable
private fun QrBlock(net: ShareNet) {
    val colors = Csq.colors
    val code = remember(net) { qrOf(wifiQrText(net)) }
    val says = stringResource(R.string.share_qr)
    Column(
        Modifier.fillMaxWidth().background(colors.raised, RoundedCornerShape(20.dp)).padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (code != null) QrPicture(code, Modifier.size(196.dp).semantics { contentDescription = says })
        Text(stringResource(R.string.share_qr_text), style = Type.fact, color = colors.text, textAlign = TextAlign.Center)
    }
}

/** Dark on white in both themes, with the quiet border a camera needs. */
@Composable
private fun QrPicture(code: ByteMatrix, modifier: Modifier) {
    Canvas(modifier.background(Color.White, RoundedCornerShape(14.dp))) {
        // whole pixels: a hairline between two dark squares is noise to a camera
        val step = (size.minDimension / (code.width + 2 * QUIET)).toInt().coerceAtLeast(1).toFloat()
        val left = ((size.width - step * code.width) / 2).toInt().toFloat()
        val top = ((size.height - step * code.height) / 2).toInt().toFloat()
        for (y in 0 until code.height) for (x in 0 until code.width) {
            if (code.get(x, y).toInt() == 1) drawRect(QrInk, Offset(left + x * step, top + y * step), Size(step, step))
        }
    }
}

private const val QUIET = 3
private val QrInk = Color(0xFF101216)

internal fun qrOf(text: String): ByteMatrix? = runCatching {
    // a name in Latin letters alone goes without the mark of the alphabet, which old cameras do not know
    val plain = text.all { it.code < 128 }
    Encoder.encode(text, ErrorCorrectionLevel.M, if (plain) emptyMap<EncodeHintType, Any>() else mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")).matrix
}.getOrNull()

@Composable
private fun NetRow(label: String, value: String, copy: String, mono: Boolean = false, onCopy: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = Type.sub, color = Csq.colors.muted)
            Text(
                value, color = Csq.colors.text,
                style = Type.body.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, fontFamily = if (mono) FontFamily.Monospace else null),
            )
        }
        IconBtn(Icons.copy, copy, onCopy, small = true, tint = Csq.colors.muted)
    }
}

@StringRes
internal fun cableSays(look: CableLook): Int = when (look) {
    CableLook.Off -> R.string.share_cable_row_off
    CableLook.Plain -> R.string.share_cable_row_plain
    CableLook.Coming -> R.string.share_cable_row_coming
    CableLook.Vpn -> R.string.share_cable_row_vpn
    CableLook.Past -> R.string.share_cable_row_past
}

/** A computer at the phone's cable: switched on here, or said where it goes. */
@Composable
private fun CableRow(look: CableLook, acts: ShareSheetActs) {
    val colors = Csq.colors
    val says = cableSays(look)
    val tone = when (look) {
        CableLook.Off, CableLook.Plain, CableLook.Coming -> colors.muted
        CableLook.Vpn -> colors.ok
        CableLook.Past -> colors.warn
    }
    val tap = when (look) {
        CableLook.Off -> acts.cable
        CableLook.Past -> acts.setting
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).then(if (tap != null) Modifier.clickable(role = Role.Button, onClick = tap) else Modifier)
            .semantics(mergeDescendants = true) {}.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.computer, contentDescription = null, modifier = Modifier.size(20.dp), tint = tone)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.share_cable_row), style = Type.body, color = colors.text)
            Text(stringResource(says), style = Type.sub, color = tone)
        }
        if (look == CableLook.Past) Icon(Icons.external, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
    }
}

@Composable
private fun LinkRow(title: String, sub: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.body, color = Csq.colors.text)
            Text(sub, style = Type.sub, color = Csq.colors.muted)
        }
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted)
    }
}
