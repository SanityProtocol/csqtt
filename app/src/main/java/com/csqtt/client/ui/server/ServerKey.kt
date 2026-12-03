package com.csqtt.client.ui.server

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.R
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.FactKind
import com.csqtt.client.ui.components.Facts
import com.csqtt.client.ui.components.SecretField
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.SecretDrafts

/**
 * «Вход без пароля» and «Отключить вход без пароля» of a VPS (APP-PLAN §6.3, P2 B2; P3 B4b-2, the operator 2026-12-03):
 * the question, and the dialog stays while the server is signed in to — its answer is said in it, or the dialog closes
 * with the line in the messages. [arg] is «<vps>|on» or «<vps>|off».
 */
@Composable
internal fun LoginKeyDialog(arg: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val context = LocalContext.current.applicationContext
    val on = arg.substringAfter('|') == "on"
    val entry = rememberVps(arg.substringBefore('|'), close) ?: return
    val work by deploy.keyWork.collectAsStateWithLifecycle()
    val mine = work?.takeIf { it.vps == entry.index && it.on == on }
    val busy = mine?.busy == true
    val root = entry.login.trim() == "root"
    val draft = "key-off:${entry.index}:password"
    var asked by rememberSaveable { mutableStateOf(false) }
    val leave = {
        if (!busy) {
            if (mine != null) deploy.keyWork.value = null
            SecretDrafts.clear("key-off:${entry.index}:")
            close()
        }
    }
    // the work ended well: the dialog goes, its line stays in the messages
    LaunchedEffect(mine) {
        val done = mine?.done
        if (mine != null && !mine.busy && done != null) {
            deploy.keyWork.value = null
            SecretDrafts.clear("key-off:${entry.index}:")
            owners.messages.show(done)
            close()
        }
    }
    val password = SecretDrafts[draft]
    DialogFrame(
        title = stringResource(if (on) R.string.server_key_on_title else R.string.server_key_off_title),
        subtitle = "${entry.login.trim()}@${entry.host}",
        onDismiss = leave,
        dismissOnOutside = !busy,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), leave)
            Btn(
                stringResource(if (on) R.string.server_key_on_button else R.string.server_key_off_button),
                {
                    asked = true
                    val started = when {
                        on -> deploy.keyOn(entry.index)
                        root && password.isEmpty() -> false
                        else -> deploy.keyOff(entry.index, password.takeIf { root })
                    }
                    if (!started && !(root && !on && password.isEmpty())) owners.messages.show(context.getString(R.string.server_key_wait))
                },
                kind = BtnKind.Primary, busy = busy, enabled = !busy,
            )
        },
    ) {
        if (on) {
            Text(stringResource(R.string.server_key_on_text, entry.login.trim()), style = Type.body, color = Csq.colors.text)
            Facts(
                listOf(
                    if (root) FactKind.Gone to stringResource(R.string.server_key_on_root_password)
                    else FactKind.Kept to stringResource(R.string.server_key_on_sudo_password, entry.login.trim()),
                    FactKind.Info to stringResource(R.string.server_key_on_line, if (root) "/root" else "/home/${entry.login.trim()}"),
                    FactKind.Info to stringResource(if (root) R.string.server_key_on_first_root else R.string.server_key_on_first_sudo),
                ),
            )
        } else {
            Text(
                stringResource(if (root) R.string.server_key_off_text_root else R.string.server_key_off_text_sudo, entry.login.trim()),
                style = Type.body, color = Csq.colors.text,
            )
            if (root) {
                SecretField(
                    stringResource(R.string.server_key_off_password), draft,
                    error = stringResource(R.string.server_err_password).takeIf { asked && password.isEmpty() },
                    hint = stringResource(R.string.server_key_off_hint),
                )
            }
        }
        mine?.failure?.let { Text(it, style = Type.fact, color = Csq.colors.danger) }
    }
}
