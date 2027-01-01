package com.csqtt.client.ui.server

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.csqtt.client.CreateTexts
import com.csqtt.client.R
import com.csqtt.client.ServerCopy
import com.csqtt.client.TunnelManager
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.SecretField
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.SecretDrafts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The copy the form of VPS n starts its server from (card p3-backup), and a file whose password is still asked. They hold
 * everybody's passwords: in memory alone, and gone with the form's own ([CreateDrafts.clear]).
 */
internal object CreateCopies {
    private val taken = mutableStateMapOf<Int, ServerCopy>()
    private val locked = mutableStateMapOf<Int, ServerCopy.Read.Locked>()
    private val unfilled = HashSet<Int>()

    operator fun get(vps: Int): ServerCopy? = taken[vps]
    fun asked(vps: Int): ServerCopy.Read.Locked? = locked[vps]

    /** What reading a file came to; the words of a refusal, else null. */
    fun take(vps: Int, read: ServerCopy.Read): String? = when (read) {
        is ServerCopy.Read.Opened -> null.also {
            locked -= vps
            taken[vps] = read.copy
            unfilled += vps
        }
        is ServerCopy.Read.Locked -> null.also { locked[vps] = read }
        is ServerCopy.Read.Refused -> read.text
    }

    /** The copy taken since the form was last filled from one, once: the form that is on the screen by then is filled from it. */
    fun toFill(vps: Int): ServerCopy? = taken[vps].takeIf { unfilled.remove(vps) }

    fun forgetAsked(vps: Int) {
        locked -= vps
    }

    /** The form goes on for VPS [to], which its copy fills anew. */
    fun move(from: Int, to: Int) {
        clear(to)
        taken[from]?.let {
            taken[to] = it
            unfilled += to
        }
        locked[from]?.let { locked[to] = it }
        clear(from)
    }

    fun clear(vps: Int) {
        taken -= vps
        locked -= vps
        unfilled -= vps
    }
}

/** The file whole, or null; one over the limit comes a byte longer than it, and is refused by its size. */
private fun fileOf(context: Context, uri: Uri): ByteArray? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val part = ByteArray(64 * 1024)
        while (out.size() <= ServerCopy.FILE_LIMIT) {
            val read = input.read(part)
            if (read < 0) break
            out.write(part, 0, read)
        }
        out.toByteArray()
    }
}.getOrNull()

/**
 * «Из резервной копии» of VPS [vps]'s form: the file picked, its password asked where it has one, and what is in it
 * ([CreateCopies]). [onDropped] after ✕. [missing]: the form was sent with a copy this process no longer has.
 */
@Composable
internal fun CopyRow(vps: Int, missing: Boolean, onDropped: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val unread = stringResource(R.string.server_copy_unread)
    var refused by remember(vps) { mutableStateOf<String?>(null) }
    var reading by remember(vps) { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            reading = true
            refused = null
            TunnelManager.scope.launch(Dispatchers.Main) {
                val read = withContext(Dispatchers.Default) { fileOf(context, uri)?.let(ServerCopy::read) }
                reading = false
                refused = if (read == null) unread else CreateCopies.take(vps, read)
            }
        }
    }
    val copy = CreateCopies[vps]
    Card(flush = true) {
        if (copy != null) {
            Cell(copy.title(), sub = copy.inside, trailing = {
                IconBtn(Icons.close, stringResource(R.string.server_copy_drop), onDropped, small = true)
            })
        } else BoxWithConstraints {
            val said = refused ?: CreateTexts.COPY_GONE.takeIf { missing }
            val button = @Composable {
                Btn(stringResource(R.string.server_copy_pick), {
                    // (a phone with no app to pick files with has no such window)
                    runCatching { pick.launch(arrayOf("*/*")) }.onFailure { messages.show(unread) }
                }, small = true, busy = reading)
            }
            // beside the button, or ✕ with it, the words need this much, in letters of the usual size
            val under = missing || maxWidth / LocalDensity.current.fontScale < 300.dp
            Column {
                Cell(
                    stringResource(R.string.server_copy_title), sub = said ?: stringResource(R.string.server_copy_sub),
                    subColor = if (said != null) Csq.colors.danger else null,
                    trailing = {
                        if (missing) IconBtn(Icons.close, stringResource(R.string.server_copy_drop), onDropped, small = true) else if (!under) button()
                    },
                )
                if (under) Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { button() }
            }
        }
    }
    CreateCopies.asked(vps)?.let { CopyPassword(vps, it) }
}

/** «Копия с паролем»: the file is opened here, on the phone. */
@Composable
private fun CopyPassword(vps: Int, file: ServerCopy.Read.Locked) {
    val draft = CreateDrafts.key(vps, "copy-password")
    var opening by remember(file) { mutableStateOf(false) }
    var refused by remember(file) { mutableStateOf<String?>(null) }
    val leave = {
        SecretDrafts.clear(draft)
        CreateCopies.forgetAsked(vps)
    }
    val open = {
        val password = SecretDrafts[draft]
        if (password.isNotEmpty() && !opening) {
            opening = true
            refused = null
            TunnelManager.scope.launch(Dispatchers.Main) {
                val read = withContext(Dispatchers.Default) { file.open(password) }
                opening = false
                // the window closed, or another file picked, meanwhile
                if (CreateCopies.asked(vps) === file) {
                    refused = CreateCopies.take(vps, read)
                    if (read is ServerCopy.Read.Opened) SecretDrafts.clear(draft)
                }
            }
        }
    }
    DialogFrame(
        title = stringResource(R.string.server_copy_locked), onDismiss = leave, dismissOnOutside = false,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), leave)
            Btn(stringResource(R.string.server_copy_open), open, kind = BtnKind.Primary, busy = opening, enabled = SecretDrafts[draft].isNotEmpty())
        },
    ) {
        Text(stringResource(R.string.server_copy_locked_text), style = Type.body, color = Csq.colors.text)
        SecretField(
            stringResource(R.string.server_copy_password), draft, error = refused,
            hint = stringResource(R.string.server_copy_password_hint), onDone = open,
        )
    }
}
