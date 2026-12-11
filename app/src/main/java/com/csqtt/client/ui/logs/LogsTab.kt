package com.csqtt.client.ui.logs

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.BuildConfig
import com.csqtt.client.LogBook
import com.csqtt.client.LogEntry
import com.csqtt.client.LogFilter
import com.csqtt.client.LogLevel
import com.csqtt.client.LogLevelFilter
import com.csqtt.client.LogSource
import com.csqtt.client.LogText
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import com.csqtt.client.copySensitive
import com.csqtt.client.shareLogFile
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.TermKind
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Ink
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.server.ServerQuestionCards
import com.csqtt.client.ui.shell.LocalOwners
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** At most this often the tab copies the log while records keep coming; nothing while none do (B5g). */
private const val LOG_VIEW_REFRESH_MS = 250L

/**
 * «Логи» (P3 B6a-1; boards F-Logs, F-LogsEmpty, F-LogsDark): the title with copy, share and clear, «Сервер»'s questions
 * (K0), the level and source filters (K6) and the records in the terminal's look, dark in both themes.
 */
@Composable
internal fun LogsTab(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owners = LocalOwners.current
    // the log is read only while this tab is shown and the app is started; the book's version moves on every change, and
    // a StateFlow keeps only the latest one while the copy below waits, so a burst costs one copy per refresh
    val book = LogBook.app
    val records by remember {
        book.version.map { book.snapshot() }.onEach { delay(LOG_VIEW_REFRESH_MS) }
    }.collectAsStateWithLifecycle(initialValue = remember { book.snapshot() })
    // the filters are how the screen is read: kept with it (rule 2), by name — a fresh start begins at the board's
    var levelName by rememberSaveable { mutableStateOf(LogLevelFilter.Normal.name) }
    var sourceName by rememberSaveable { mutableStateOf("") }
    val level = LogLevelFilter.entries.firstOrNull { it.name == levelName } ?: LogLevelFilter.Normal
    val source = LogSource.entries.firstOrNull { it.name == sourceName }
    val shown = remember(records, level, source) { LogFilter.shown(records, level, source) }
    // follows the newest record unless the user dragged the list up to read; «Очистить логи» follows again at its tap
    // (the review's F6: a clear seen only through the next copy could be missed while records kept coming)
    val follow = remember { mutableStateOf(true) }
    // the errors are read while «Логи» is on screen with the app in front and every source shown: one that arrives then
    // raises no badge over the tab being read, and one a source filter hides stays unread (B0's carry; the review's F3)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(source, lifecycle) {
        if (source != null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            book.unreadErrors.collect { if (it > 0) TunnelManager.clearUnreadErrors() }
        }
    }
    val copied = stringResource(R.string.logs_copied)

    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f).padding(horizontal = 16.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.tab_logs), style = Type.title, color = Csq.colors.text,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                // copy and share take the whole log, whatever the filter shows: the file is the log, the filter a way to
                // read it (B6a-1 — DESIGN)
                val any = records.isNotEmpty()
                IconBtn(Icons.copy, stringResource(R.string.logs_copy), {
                    if (context.copySensitive(COPY_LABEL, exportText(book.snapshot()))) owners.messages.show(copied)
                }, enabled = any)
                IconBtn(Icons.share, stringResource(R.string.logs_share), { context.shareLogFile(exportText(book.snapshot())) }, enabled = any)
                IconBtn(Icons.trash, stringResource(R.string.logs_clear), {
                    TunnelManager.clearLogs()
                    follow.value = true
                }, enabled = any)
            }
            ServerQuestionCards()
            Filters(level, source, onLevel = { levelName = it.name }, onSource = { sourceName = it?.name.orEmpty() })
            Terminal(records.isEmpty(), shown, follow, Modifier.weight(1f))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Filters(level: LogLevelFilter, source: LogSource?, onLevel: (LogLevelFilter) -> Unit, onSource: (LogSource?) -> Unit) {
    val levels = listOf(
        LogLevelFilter.Errors to R.string.logs_level_errors,
        LogLevelFilter.Normal to R.string.logs_level_normal,
        LogLevelFilter.Detailed to R.string.logs_level_detailed,
    )
    val sources = listOf(
        null to R.string.logs_source_all,
        LogSource.Tunnel to R.string.logs_source_tunnel,
        LogSource.Deploy to R.string.logs_source_deploy,
        LogSource.Vk to R.string.logs_source_vk,
    )
    // the level and the source, a row each: side by side they wrap on every phone, the rule between them left at a row's end
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((value, label) in levels) FilterChip(stringResource(label), value == level) { onLevel(value) }
        }
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((value, label) in sources) FilterChip(stringResource(label), value == source) { onSource(value) }
        }
    }
}

/** A filter's choice: the accent's soft ground while chosen, the raised one with muted text when not (the board's). */
@Composable
private fun FilterChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val colors = Csq.colors
    Box(
        // drawn 30 dp high as the board's; Compose's hit test already widens a smaller target to 48 dp, and a 48 dp layout
        // box spread the rows ~24 dp apart (the review's F7, the check's W1; the operator, 2026-12-11: «B: as the board»)
        Modifier.defaultMinSize(minHeight = 30.dp)
            .clip(Shape.pill)
            .background(if (selected) colors.accentSoft else colors.raised)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.chip, color = if (selected) colors.accentText else colors.muted)
    }
}

@Composable
private fun Terminal(empty: Boolean, shown: List<LogEntry>, followState: MutableState<Boolean>, modifier: Modifier) {
    val listState = rememberLazyListState()
    val isDeploying by LocalOwners.current.deploy.busy.collectAsStateWithLifecycle()
    // follows the newest record unless the user dragged the list up to read; a drag that ends at the bottom follows again.
    // Only the user's drags decide it: the tab's own scroll to the end never does
    var follow by followState
    LaunchedEffect(listState) {
        var dragged = false
        launch { listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) dragged = true } }
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && dragged) {
                dragged = false
                follow = !listState.canScrollForward
            }
        }
    }
    LaunchedEffect(shown, isDeploying) {
        if (shown.isNotEmpty() && (follow || isDeploying) && !listState.isScrollInProgress) listState.scrollToItem(shown.lastIndex)
    }
    Box(
        modifier.fillMaxWidth().clip(Shape.context).background(Ink.termBg).border(1.dp, Csq.colors.line, Shape.context),
        contentAlignment = Alignment.Center,
    ) {
        when {
            empty -> Column(
                Modifier.padding(horizontal = 20.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                androidx.compose.material3.Icon(Icons.terminal, contentDescription = null, tint = Ink.termMuted)
                Text(stringResource(R.string.logs_empty_title), style = Type.bodyStrong, color = Ink.termText, textAlign = TextAlign.Center)
                Text(stringResource(R.string.logs_empty_hint), style = Type.sub, color = Ink.termMuted, textAlign = TextAlign.Center)
            }
            shown.isEmpty() -> Text(
                stringResource(R.string.logs_filter_empty), style = Type.sub, color = Ink.termMuted, textAlign = TextAlign.Center,
                modifier = Modifier.padding(20.dp),
            )
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                items(shown, key = { it.id }, contentType = { if (it.separator) "heading" else "line" }) { entry -> Record(entry) }
            }
        }
    }
}

@Composable
private fun Record(entry: LogEntry) {
    val tag = stringResource(
        when (LogFilter.source(entry)) {
            LogSource.Tunnel -> R.string.logs_tag_tunnel
            LogSource.Deploy -> R.string.logs_tag_deploy
            LogSource.Vk -> R.string.logs_tag_vk
        },
    )
    // one paragraph: the time and the source's tag inline before the text, which flows under them — beside them as a
    // column, a narrow screen at a large font broke the text's words in two (the renders at 360 dp, font 1.3). A heading
    // («Подключение #N», «Деплой») says its own source: no tag
    val text = remember(entry, tag) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = Ink.termMuted)) { append(LogText.time(entry.timeMs)) }
            append("  ")
            if (!entry.separator) {
                withStyle(SpanStyle(color = Ink.termTag, background = Ink.termTagBg, fontSize = Type.tag.fontSize, fontWeight = FontWeight.SemiBold)) {
                    // narrow no-break spaces: a thin space is a break point, and the one after the tag went at a line's end
                    append("\u202F$tag\u202F")
                }
                append("  ")
            }
            withStyle(SpanStyle(color = inkOf(kindOf(entry)), fontWeight = if (entry.separator) FontWeight.SemiBold else null)) {
                append(LogFilter.text(entry))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text, style = Type.term, modifier = Modifier.weight(1f))
        if (entry.count > 1) {
            Text(
                "×${entry.count}", style = Type.tag, color = Ink.termCount,
                modifier = Modifier.padding(top = 2.dp).background(Ink.termCountBg, RoundedCornerShape(8.dp)).padding(horizontal = 6.dp),
            )
        }
    }
}

private fun inkOf(kind: TermKind) = when (kind) {
    TermKind.Error -> Ink.termError
    TermKind.Ok -> Ink.termOk
    TermKind.Info -> Ink.termInfo
    else -> Ink.termText
}

/** A record's colour: an error red, a success green, what a connection started with blue, the rest the text's. */
private fun kindOf(entry: LogEntry): TermKind = when {
    entry.isError -> TermKind.Error
    entry.level == LogLevel.OK -> TermKind.Ok
    entry.key == RUN_START_KEY -> TermKind.Info
    else -> TermKind.Plain
}

private const val RUN_START_KEY = "run_start"
private const val COPY_LABEL = "CSQTT Logs"

/** The copied or shared log, under a header that says what wrote it and when; no secret is in either (B5g). */
private fun exportText(entries: List<LogEntry>): String = LogText.export(
    entries,
    LogText.header(
        appVersion = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE.toLong(),
        androidRelease = Build.VERSION.RELEASE,
        sdk = Build.VERSION.SDK_INT,
        device = "${Build.MANUFACTURER} ${Build.MODEL}",
        nowMs = System.currentTimeMillis(),
    ),
)
