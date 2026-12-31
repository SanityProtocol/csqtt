package com.csqtt.client.ui.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CertRead
import com.csqtt.client.CertSpec
import com.csqtt.client.CreateTexts
import com.csqtt.client.InstanceViews
import com.csqtt.client.R
import com.csqtt.client.RunRequest
import com.csqtt.client.VpsState
import com.csqtt.client.Work
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.Loader
import com.csqtt.client.ui.components.RadioMark
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.components.ValueBox
import com.csqtt.client.ui.components.ValueRow
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.deploy.run.Addresses
import com.csqtt.deploy.run.CertFiles
import com.csqtt.deploy.run.Maintenance
import com.csqtt.deploy.run.OwnCert
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

// «Сертификат панели» (csqtt 2.6.1 item 39): the panel's certificate from files its owner's own program keeps on the server.

/** «Создать новый»'s three ways to a certificate; [onChoice] gets (Let's Encrypt, own files). */
@Composable
internal fun CertChoice(le: Boolean, files: Boolean, noneSub: Int, onChoice: (Boolean, Boolean) -> Unit) = Card(flush = true) {
    val none = !le && !files
    Cell(stringResource(R.string.server_cert_le), sub = stringResource(R.string.server_cert_le_sub), selected = le, onClick = { onChoice(true, false) },
        leading = { RadioMark(le) }, divided = false)
    Cell(stringResource(R.string.server_cert_files), sub = stringResource(R.string.server_cert_files_sub), selected = files, onClick = { onChoice(false, true) },
        leading = { RadioMark(files) }, divided = true)
    Cell(stringResource(R.string.server_cert_none), sub = stringResource(noneSub), selected = none, onClick = { onChoice(false, false) },
        leading = { RadioMark(none) }, divided = true)
}

/** The two files' fields, in the form and in the sheet: two lines each, so a path's end, which tells the two apart, is seen. */
@Composable
internal fun CertFields(chain: String, onChain: (String) -> Unit, chainError: String?, key: String, onKey: (String) -> Unit, keyError: String?) {
    val path = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
    // (a field of several lines takes a line's end from the keyboard or a paste: no path has one)
    fun line(text: String) = text.filterNot { it == '\n' || it == '\r' }
    Field(
        stringResource(R.string.server_cert_chain), chain, { onChain(line(it)) }, placeholder = "/etc/letsencrypt/live/vpn.example.com/fullchain.pem",
        error = chainError, hint = stringResource(R.string.server_cert_chain_hint).takeIf { chainError == null }, mono = true, keyboard = path, lines = 2,
    )
    Field(
        stringResource(R.string.server_cert_key), key, { onKey(line(it)) }, placeholder = "/etc/letsencrypt/live/vpn.example.com/privkey.pem",
        error = keyError, mono = true, keyboard = path, lines = 2,
    )
}

private val RU: Locale = Locale.forLanguageTag("ru")

/** «14 марта 2027» of the server's «14.03.2027»; as it came when it is no date. */
private fun longDay(day: String): String = runCatching {
    LocalDate.parse(day, DateTimeFormatter.ofPattern("dd.MM.yyyy")).format(DateTimeFormatter.ofPattern("d MMMM yyyy", RU))
}.getOrDefault(day)

/** The sheet of one server ([arg]: its VPS and its key in the list), read from the server when it opens. */
@Composable
internal fun ServerCertSheet(arg: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val entry = rememberVps(arg.substringBefore('|'), close) ?: return
    val states by deploy.states.collectAsStateWithLifecycle()
    val profiles by LocalStore.current.serverProfiles.collectAsStateWithLifecycle(initialValue = null)
    val phone = profiles ?: return
    val box = when (val state = states[entry.index]) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }
    val view = if (box == null) null else remember(box, entry, phone) {
        InstanceViews.of(box, entry.index, entry.host, phone).firstOrNull { it.key == arg.substringAfter('|') }
    }
    val id = view?.let { runCatching { Maintenance.idOf(it.entry.installation) }.getOrNull() }
    if (view == null || id == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    var attempt by remember { mutableIntStateOf(0) }
    val read by produceState<CertRead>(CertRead.Reading, id, attempt) {
        value = CertRead.Reading
        value = deploy.readCert(entry.index, view.label, id)
    }
    Sheet(onDismiss = close, title = stringResource(R.string.server_cert_title), subtitle = view.title) {
        when (val now = read) {
            CertRead.Reading -> Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Loader(18.dp, Csq.colors.accentText)
                Text(stringResource(R.string.server_cert_reading), style = Type.sub, color = Csq.colors.muted)
            }
            is CertRead.Failed -> {
                Text(now.reason, style = Type.sub, color = Csq.colors.danger)
                EndRow {
                    TextBtn(stringResource(R.string.action_close), close)
                    Btn(stringResource(R.string.server_retry), { attempt++ }, kind = BtnKind.Primary)
                }
            }
            is CertRead.Read -> CertBody(entry.index, id, view.label, now, { files, panel ->
                RunRequest(Work.Certificate, view.key, profile = view.recordProfile?.index, tunnelProfiles = view.profiles.map { it.index }, cert = CertSpec(files, panel))
            }, close)
        }
    }
}

@Composable
private fun CertBody(vps: Int, id: String, name: String, now: CertRead.Read, request: (CertFiles?, String) -> RunRequest, close: () -> Unit) {
    val owners = LocalOwners.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var chain by rememberSaveable { mutableStateOf(now.files?.chain.orEmpty()) }
    var key by rememberSaveable { mutableStateOf(now.files?.key.orEmpty()) }
    var panel by rememberSaveable { mutableStateOf(now.panel) }
    // what is wrong with a field, the phone's word or the server's: shown until that field is changed ("" is of no field)
    var refused by remember { mutableStateOf(emptyMap<String, String>()) }
    var busy by remember { mutableStateOf(false) }
    if (now.why.isNotEmpty()) {
        val until = if (now.until.isEmpty()) stringResource(R.string.server_cert_old) else stringResource(R.string.server_cert_old_until, longDay(now.until))
        NoteCard(Icons.warning, Csq.colors.warn, stringResource(R.string.server_cert_refused), "${now.why}. $until")
    }
    if (now.files == null) {
        Text(stringResource(R.string.server_cert_about), style = Type.sub, color = Csq.colors.muted)
    } else {
        ValueBox {
            if (now.names.isNotEmpty()) ValueRow(stringResource(R.string.server_cert_names), now.names, divided = false)
            if (now.over.isNotEmpty()) ValueRow(stringResource(R.string.server_cert_state), now.over, divided = false, danger = true)
            else if (now.until.isNotEmpty()) ValueRow(stringResource(R.string.server_cert_until), longDay(now.until), divided = now.names.isNotEmpty())
        }
    }
    CertFields(
        chain, { chain = it; refused = refused - CreateTexts.CHAIN }, refused[CreateTexts.CHAIN],
        key, { key = it; refused = refused - CreateTexts.KEY }, refused[CreateTexts.KEY],
    )
    Field(
        stringResource(R.string.server_create_panel), panel, { panel = it.trim(); refused = refused - "panel" }, error = refused["panel"],
        hint = stringResource(R.string.server_create_address_hint).takeIf { "panel" !in refused },
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
    )
    val changed = !panel.equals(now.panel, ignoreCase = true)
    if (changed && "panel" !in refused && Addresses.problem(panel) == null) {
        NoteCard(Icons.warning, Csq.colors.warn, stringResource(R.string.server_cert_moves), stringResource(R.string.server_cert_moves_text))
    }
    refused[""]?.let { Text(it, style = Type.sub, color = Csq.colors.danger) }
    if (now.files != null) Column(Modifier.fillMaxWidth()) {
        TextBtn(stringResource(R.string.server_cert_stop), {
            if (!busy) {
                startRun(context, owners, vps, request(null, ""))
                close()
            }
        }, danger = true)
        Text(stringResource(R.string.server_cert_stop_sub), style = Type.sub, color = Csq.colors.muted, modifier = Modifier.padding(horizontal = 12.dp))
    }
    EndRow {
        TextBtn(stringResource(if (now.files == null) R.string.action_cancel else R.string.action_close), close)
        Btn(
            stringResource(R.string.server_cert_put),
            {
                val files = CertFiles(chain.trim(), key.trim())
                refused = buildMap {
                    OwnCert.problem(files.chain)?.let { put(CreateTexts.CHAIN, it) }
                    OwnCert.problem(files.key)?.let { put(CreateTexts.KEY, it) }
                    Addresses.problem(panel)?.let { put("panel", it) }
                }
                if (refused.isEmpty()) {
                    busy = true
                    scope.launch {
                        refused = owners.deploy.checkCert(vps, name, id, files, panel, changed)
                        busy = false
                        if (refused.isEmpty()) {
                            startRun(context, owners, vps, request(files, panel))
                            close()
                        }
                    }
                }
            },
            kind = BtnKind.Primary, busy = busy, enabled = !busy, modifier = Modifier.widthIn(min = 140.dp),
        )
    }
}
