package com.csqtt.client.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.csqtt.client.BuildConfig
import com.csqtt.client.CsqttConstants.Links
import com.csqtt.client.LogBook
import com.csqtt.client.Messages
import com.csqtt.client.R
import com.csqtt.client.copySensitive
import com.csqtt.client.deviceLines
import com.csqtt.client.supportReport
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.ScreenFrame
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.design.CGlyph
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The running build's version as a user reads it («2.6.0»): every screen here takes it from the build, none writes it. */
internal val shownVersion: String get() = BuildConfig.VERSION_NAME.removePrefix("v")

/** «Что нового в 2.6.0» (P3 B6b-1, F-WhatsNew): a sheet of «Настройки». A lead and one array of lines, this release's words. */
@Composable
internal fun WhatsNewSheet(close: () -> Unit) {
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    val colors = Csq.colors
    Sheet(close, stringResource(R.string.whats_new_title, shownVersion), stringResource(R.string.whats_new_installed)) {
        Text(stringResource(R.string.whats_new_heading), style = Type.section, color = colors.muted,
            modifier = Modifier.padding(horizontal = 2.dp).semantics { heading() })
        // the lead without a bullet, then the release's lines; both change with every release
        Text(stringResource(R.string.whats_new_lead), style = Type.body, color = colors.text)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            stringArrayResource(R.array.whats_new_lines).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("•", style = Type.body, color = colors.text)
                    Text(line, style = Type.body, color = colors.text, modifier = Modifier.weight(1f))
                }
            }
        }
        HorizontalDivider(color = colors.lineSoft)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(stringResource(R.string.whats_new_issues), { openOutside(context, Links.ISSUES, messages) }, Modifier.weight(1f), icon = Icons.search)
            // one short word on the button; TalkBack says what it does (the review's F5)
            val reportSaid = stringResource(R.string.whats_new_report_said)
            Btn(stringResource(R.string.whats_new_report), { openOutside(context, Links.NEW_ISSUE, messages) },
                Modifier.weight(1f).semantics { contentDescription = reportSaid },
                kind = BtnKind.Primary, icon = Icons.warning)
        }
    }
}

/**
 * «О приложении» (P3 B6b-1, F-About; D11, §8.4): this build and amurcanov's csqtt it is based on, the people, our links,
 * the report for whoever helps, the licence. Every sub line wraps: nothing here is cut short.
 */
@Composable
internal fun AboutScreen(close: () -> Unit) {
    val context = LocalContext.current
    val nav = LocalNav.current
    val messages = LocalOwners.current.messages
    val colors = Csq.colors
    val open = { url: String -> openOutside(context, url, messages) }
    ScreenFrame(stringResource(R.string.about_title), onBack = close) {
        Card {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp).clip(RoundedCornerShape(18.dp)).background(colors.accent), contentAlignment = Alignment.Center) {
                    CGlyph(40.dp, colors.onAccent)
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.about_app, shownVersion), style = Type.dialogTitle, color = colors.text)
                    Text(stringResource(R.string.about_build), style = Type.sub, color = colors.muted)
                    Text(stringResource(R.string.about_based_on), style = Type.sub, color = colors.muted)
                }
            }
        }
        Section(stringResource(R.string.about_people))
        Card(flush = true) {
            Person("A", "amurcanov", stringResource(R.string.about_amurcanov_role)) { open(Links.DEVELOPER_PROFILE) }
            Person("SP", "SanityProtocol", stringResource(R.string.about_sanity_role), divided = true) { open(Links.SANITY_PROFILE) }
        }
        Section(stringResource(R.string.about_links))
        Card(flush = true) {
            LinkCell(Icons.code, stringResource(R.string.about_source)) { open(Links.REPOSITORY) }
            LinkCell(Icons.send, stringResource(R.string.about_telegram), Links.TELEGRAM_HANDLE, divided = true) { open(Links.TELEGRAM) }
            LinkCell(Icons.search, stringResource(R.string.about_issues), divided = true) { open(Links.ISSUES) }
            LinkCell(Icons.warning, stringResource(R.string.about_report_bug), divided = true) { open(Links.NEW_ISSUE) }
            val collected = stringResource(R.string.about_collected)
            val notCopied = stringResource(R.string.about_collect_failed)
            Cell(
                stringResource(R.string.about_collect), sub = stringResource(R.string.about_collect_sub), divided = true,
                leading = { Icon(Icons.file, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted) },
                onClick = {
                    // copied, not shared: it goes into the issue the row above opens; «Логи» keeps «Поделиться файлом»
                    val report = supportReport(deviceLines(), LogBook.app.snapshot())
                    messages.show(if (context.copySensitive(REPORT_LABEL, report)) collected else notCopied)
                },
            )
        }
        Section(stringResource(R.string.about_licence_section))
        Card(flush = true) {
            Cell(
                stringResource(R.string.about_licence), sub = stringResource(R.string.about_licence_sub),
                onClick = { nav.open(Routes.licences()) },
                leading = { Icon(Icons.shield, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted) },
                trailing = { Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted) },
            )
        }
        Box(Modifier.padding(bottom = 16.dp))
    }
}

/**
 * «Лицензии» (P3 B6b-1): the files the app ships in `assets/licenses/`, one after another under their names, in the
 * screen's one scroll — the app's own licence and notices first, then each component's.
 */
@Composable
internal fun LicencesScreen(close: () -> Unit) {
    val context = LocalContext.current
    val colors = Csq.colors
    var texts by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    LaunchedEffect(Unit) { texts = withContext(Dispatchers.IO) { readLicences(context) } }
    ScreenFrame(stringResource(R.string.licences_title), onBack = close) {
        texts?.forEach { (name, text) ->
            Section(name)
            Card { Text(text, style = Type.fact, color = colors.text) }
        }
        Box(Modifier.padding(bottom = 16.dp))
    }
}

/** The shipped licence files in the order «Лицензии» shows them: the app's own first, by name; null where none is shipped. */
internal fun readLicences(context: Context): List<Pair<String, String>> {
    val names = runCatching { context.assets.list(LICENCES_DIR)?.toList() }.getOrNull().orEmpty()
    return names.sortedWith(compareBy({ !it.startsWith(OWN_LICENCE) }, { it.lowercase() })).mapNotNull { file ->
        runCatching { context.assets.open("$LICENCES_DIR/$file").bufferedReader().use { it.readText() } }.getOrNull()
            ?.let { licenceHeading(file) to reflowLicence(it) }
    }
}

/**
 * A licence file's text for a phone's width: its paragraphs (split by blank lines) as running text, the 80-column breaks
 * and the indentation gone; a line that starts an item — «1.», «(a)», «-», a rule, a label such as «Required Notice:»,
 * «Copyright», an address — keeps its own line.
 */
internal fun reflowLicence(text: String): String =
    text.replace("\r\n", "\n").split(Regex("\n\\s*\n")).map { paragraph ->
        paragraph.lines().map(String::trim).filter(String::isNotEmpty).fold(StringBuilder()) { out, line ->
            if (out.isNotEmpty()) out.append(if (ITEM.containsMatchIn(line)) "\n" else " ")
            out.append(line.replace(SPACES, " "))
        }.toString()
    }.filter(String::isNotEmpty).joinToString("\n\n")

// an item, a rule («---»), a label line («Required Notice:», «Source:», «License:»), a copyright, an address: each keeps
// its own line (the review's F6: primp's and Gooby's notice headers ran together)
private val ITEM = Regex("^(\\(?[0-9a-zA-Z]{1,3}[.)]\\s|[-*\u2022]\\s|-{3,}$|[A-Z][A-Za-z ]{0,24}:\\s|Copyright|https?://)")
private val SPACES = Regex(" {2,}")

/**
 * «Gooby-NOTICE.txt» → «Gooby · NOTICE», «primp-rustls-LICENSE» → «primp-rustls · LICENSE»: a component's own name keeps its
 * hyphens (card p3-prepublish).
 */
internal fun licenceHeading(file: String): String =
    file.removeSuffix(".txt").let { name -> name.lastIndexOf('-').let { if (it > 0) "${name.take(it)} · ${name.drop(it + 1)}" else name } }

/**
 * Opens [url] in the phone's browser; where nothing can open it, says so in the shell's message. Classic's list of browser
 * packages is not carried: the phone's own choice opens a link.
 */
internal fun openOutside(context: Context, url: String, messages: Messages) {
    val view = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(view)
    } catch (_: ActivityNotFoundException) {
        messages.show(context.getString(R.string.link_not_opened))
    } catch (_: SecurityException) {
        messages.show(context.getString(R.string.link_not_opened))
    }
}

@Composable
private fun Section(text: String) {
    Text(text, style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp, top = 6.dp).semantics { heading() })
}

@Composable
private fun Person(initials: String, name: String, role: String, divided: Boolean = false, onClick: () -> Unit) {
    val colors = Csq.colors
    Cell(
        name, sub = role, divided = divided, onClick = onClick, onClickLabel = stringResource(R.string.about_opens_outside),
        leading = {
            Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(colors.raised), contentAlignment = Alignment.Center) {
                Text(initials, style = Type.tag, color = colors.muted)
            }
        },
        trailing = { OutsideMark() },
    )
}

/** A row that leaves the app: TalkBack says so as its action, the look is the board's (the review's F9). */
@Composable
private fun LinkCell(icon: ImageVector, title: String, sub: String? = null, divided: Boolean = false, onClick: () -> Unit) {
    Cell(
        title, sub = sub, divided = divided, onClick = onClick, onClickLabel = stringResource(R.string.about_opens_outside),
        leading = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted) },
    )
}

/** The mark of a person's row that leaves the app; the row's action says it to TalkBack. */
@Composable
private fun OutsideMark() {
    Icon(Icons.external, contentDescription = null, modifier = Modifier.size(16.dp), tint = Csq.colors.muted)
}

private const val REPORT_LABEL = "CSQTT Report"
private const val LICENCES_DIR = "licenses"
private const val OWN_LICENCE = "CSQTT"
