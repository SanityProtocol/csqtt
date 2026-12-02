package com.csqtt.client.ui.server

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.DeployOwner
import com.csqtt.client.QuestionPlace
import com.csqtt.client.R
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Tab

/**
 * A question of «Сервер» as a card where it is not answered (K0; the canvas, F-HomeQuestion, F-PendingChoice): what
 * was checked, what was found, and the way to the choice.
 */
@Composable
internal fun ServerQuestionCard(title: String, text: String, action: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    Column(
        modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, colors.accent, Shape.card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.help, contentDescription = null, modifier = Modifier.size(22.dp), tint = colors.accentText)
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.bodyStrong, color = colors.text)
                if (text.isNotEmpty()) Text(text, style = Type.sub, color = colors.text)
            }
        }
        Btn(action, onOpen, Modifier.fillMaxWidth(), kind = BtnKind.Primary, icon = Icons.cloud)
    }
}

/** «Сервер», on the VPS a question is about. */
internal fun openServerQuestion(deploy: DeployOwner, nav: com.csqtt.client.ui.shell.NavModel, vps: Int?) {
    if (vps != null) deploy.show(vps)
    nav.select(Tab.Server)
}

/**
 * The questions of «Сервер» that stand, over «Логи», where a check's lines are read: the one question as its card;
 * several as one card that counts and names them — the log under it keeps its room however many VPS wait.
 */
@Composable
internal fun ServerQuestionCards(modifier: Modifier = Modifier) {
    val owners = LocalOwners.current
    val nav = LocalNav.current
    val questions by owners.questions.pending.collectAsStateWithLifecycle()
    val asked = questions.filter { it.place == QuestionPlace.Server }
    if (asked.isEmpty()) return
    val first = asked.first()
    val open = { openServerQuestion(owners.deploy, nav, DeployOwner.vpsOf(first)) }
    if (asked.size == 1) {
        ServerQuestionCard(first.title, first.text, first.action, open, modifier)
    } else {
        ServerQuestionCard(
            stringResource(R.string.server_questions_title, asked.size), asked.joinToString(" · ") { it.title },
            stringResource(R.string.server_questions_action), open, modifier,
        )
    }
}
