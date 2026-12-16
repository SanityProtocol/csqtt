package com.csqtt.client.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.MonitorSampler
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * «Монитор ресурсов» (P3 B6b-1, F-Monitor; APP-PLAN K3): no overlay and no switch — it samples only while this sheet is
 * open, every 5 s, and stops with it. The period lives with the sheet: «Сброс» begins a new one, «Стоп» halts it,
 * «Продолжить» goes on with it.
 */
@Composable
internal fun MonitorSheet(close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val colors = Csq.colors
    // the period outlives a recreate of the activity (the review's F2), and goes when the sheet closes
    val period = remember { MonitorSampler.periodOfTheSheet() }
    DisposableEffect(Unit) {
        onDispose { if (context.findActivity()?.isChangingConfigurations != true) MonitorSampler.sheetClosed() }
    }
    var running by rememberSaveable { mutableStateOf(true) }
    var resets by remember { mutableIntStateOf(0) }
    var figures by remember { mutableStateOf(period.figures) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    // the activity's: inside a sheet LocalLifecycleOwner is the sheet window's, which stays resumed while the app is off the
    // screen (found by the device test of the review's F1)
    val lifecycle = (context.findActivity() as? LifecycleOwner)?.lifecycle ?: LocalLifecycleOwner.current.lifecycle
    // the period runs only while the app is on the screen (K3, M-48; the review's F1): halted at the activity's ON_STOP and
    // going on at its ON_START, by the callbacks themselves — the shell keeps this sheet composed in the background, and
    // its coroutines are not dispatched there, so a stop taken in one would be stamped at the return
    DisposableEffect(lifecycle, running) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> if (running) period.start(SystemClock.elapsedRealtime())
                Lifecycle.Event.ON_STOP -> period.stop(SystemClock.elapsedRealtime())
                else -> Unit
            }
            now = SystemClock.elapsedRealtime()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // the looks and the clock's second, while it runs and is on the screen
    LaunchedEffect(running, resets, lifecycle) {
        if (!running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // the first look once the sheet has settled: its opening is not the app's figure (the review's F3)
            delay(SETTLE_MS)
            var nextSample = 0L
            while (isActive) {
                now = SystemClock.elapsedRealtime()
                if (now >= nextSample) {
                    val read = withContext(Dispatchers.Default) { MonitorSampler.sample(app) }
                    period.add(read)
                    figures = period.figures
                    nextSample = SystemClock.elapsedRealtime() + MonitorSampler.EVERY_MS
                }
                delay(1_000L - now % 1_000L)
            }
        }
    }
    val connection by TunnelManager.connectionState.collectAsStateWithLifecycle()
    val traffic by TunnelManager.traffic.collectAsStateWithLifecycle()
    val shown by TunnelManager.shownWorkers.collectAsStateWithLifecycle()
    val runningStreams by TunnelManager.runningWorkers.collectAsStateWithLifecycle()

    Sheet(close, stringResource(R.string.monitor_title), stringResource(R.string.monitor_sub)) {
        Card {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.monitor_period), style = Type.sub, color = colors.muted)
                    Text(clock(period.elapsedMs(now)), style = Type.dialogTitle.copy(fontFeatureSettings = "tnum"), color = colors.text)
                }
                Btn(stringResource(R.string.monitor_reset), {
                    period.reset(SystemClock.elapsedRealtime())
                    figures = period.figures
                    now = SystemClock.elapsedRealtime()
                    // a look at once, not at the old period's next one (the review's F4)
                    resets++
                }, small = true)
                Btn(
                    stringResource(if (running) R.string.monitor_stop else R.string.monitor_go_on),
                    // «Стоп» halts the period, «Продолжить» goes on with it
                    {
                        val at = SystemClock.elapsedRealtime()
                        if (running) period.stop(at) else period.start(at)
                        running = !running
                        now = at
                    },
                    kind = BtnKind.Primary, small = true, icon = if (running) Icons.stop else Icons.play,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Figure(
                stringResource(R.string.monitor_cpu), figures.cpuNow?.let(::percent),
                figures.cpuPeak?.let { peak -> stringResource(R.string.monitor_cpu_more, decimal(peak), figures.cpuAverage?.let(::decimal) ?: none()) },
                Modifier.weight(1f),
            )
            Figure(
                stringResource(R.string.monitor_pss), figures.appPssKb?.let { megabytes(it) },
                listOfNotNull(
                    // the core is always named once a look was taken (card p3-phone-2, R1): its memory, or why there is none
                    figures.appPssKb?.let {
                        figures.coreRssKb?.let { stringResource(R.string.monitor_core_rss, megabytes(it)) }
                            ?: stringResource(if (figures.coreRunning) R.string.monitor_core_unread else R.string.monitor_core_off)
                    },
                    figures.pssDeltaKb?.let { stringResource(R.string.monitor_delta, signedMegabytes(it)) },
                ).joinToString(" · ").ifEmpty { null },
                Modifier.weight(1f),
            )
        }
        Card(gap = 0.dp) {
            Heading(stringResource(R.string.monitor_parts), stringResource(R.string.monitor_every))
            val parts = figures.parts
            Value(stringResource(R.string.monitor_java), parts?.javaKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_native), parts?.nativeKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_graphics), parts?.graphicsKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_code), parts?.codeKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_stack), parts?.stackKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_other), parts?.otherKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_system), parts?.systemKb?.let { megabytes(it) })
            Value(stringResource(R.string.monitor_swap), parts?.swapKb?.let { megabytes(it) })
        }
        Card(gap = 0.dp) {
            val on = connection.powerIsOn
            Heading(stringResource(R.string.monitor_net), stringResource(if (on) R.string.monitor_tunnel_on else R.string.monitor_tunnel_off))
            if (on) {
                Value(stringResource(R.string.monitor_streams), "$shown / $runningStreams")
                Value(
                    stringResource(R.string.monitor_speed),
                    traffic?.takeIf { it.hasSpeed }?.let { "${rate(it.downBytesPerSecond)} / ${rate(it.upBytesPerSecond)}" },
                )
                Value(stringResource(R.string.monitor_total), traffic?.let { megabytes((it.totalDown + it.totalUp) / 1024) })
            }
        }
    }
}

@Composable
private fun Figure(label: String, value: String?, more: String?, modifier: Modifier) {
    val colors = Csq.colors
    Card(modifier, gap = 2.dp) {
        Text(label, style = Type.sub, color = colors.muted)
        Text(value ?: none(), style = Type.dialogTitle.copy(fontFeatureSettings = "tnum"), color = colors.text)
        if (more != null) Text(more, style = Type.sub, color = colors.muted)
    }
}

@Composable
private fun Heading(title: String, aside: String) {
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 30.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.weight(1f))
        Text(aside, style = Type.sub, color = Csq.colors.muted)
    }
}

@Composable
private fun Value(label: String, value: String?) {
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 28.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.fact, color = Csq.colors.muted, modifier = Modifier.weight(1f))
        Text(value ?: none(), style = Type.mono, color = Csq.colors.text)
    }
}

/** How long the sheet settles before its first look. */
private const val SETTLE_MS = 1_000L

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun none(): String = stringResource(R.string.monitor_none)

@Composable
private fun megabytes(kb: Long): String = stringResource(R.string.monitor_mb, megabyteFigure(kb))

@Composable
private fun signedMegabytes(kb: Long): String = stringResource(R.string.monitor_mb, signedFigure(kb))

@Composable
private fun rate(bytesPerSecond: Long): String =
    if (bytesPerSecond >= 1024L * 1024L) stringResource(R.string.monitor_mb_per_s, decimal(bytesPerSecond / 1048576.0))
    else stringResource(R.string.monitor_kb_per_s, String.format(RU, "%.0f", bytesPerSecond / 1024.0))

private val RU = Locale.forLanguageTag("ru")

/** «00:42», «1:02:05». */
internal fun clock(ms: Long): String {
    val seconds = ms / 1000
    val h = seconds / 3600
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

/** «3,1 %». */
internal fun percent(value: Double): String = decimal(value) + "\u00A0%"

/** One decimal, the Russian comma: «3,1». */
internal fun decimal(value: Double): String = String.format(RU, "%.1f", value)

/** «33» from 10 MB up, «3,0» under it — the board's. */
internal fun megabyteFigure(kb: Long): String {
    val mb = kb / 1024.0
    return if (mb >= 10) String.format(RU, "%.0f", mb) else decimal(mb)
}

/** «+0,4», «−1,2»: the period's change. */
internal fun signedFigure(kb: Long): String = (if (kb < 0) "\u2212" else "+") + decimal(kotlin.math.abs(kb) / 1024.0)
