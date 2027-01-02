package com.csqtt.client.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Type

/**
 * The app's header (§8.4): the wordmark with the running version beside it, «сборка SanityProtocol» under them, and the
 * screen's few actions on the right. In large letters that line is left out where it would take two (the operator,
 * 2027-01-02: «Maybe hide the unnecessary information so that it fits?»).
 */
@Composable
internal fun Header(version: String, modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit) {
    val colors = Csq.colors
    Row(
        modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val build = stringResource(R.string.brand_build)
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        BoxWithConstraints(Modifier.weight(1f)) {
          val fits = remember(build, measurer, density, constraints.maxWidth) {
              with(density) { fontScale <= 1f || BuildStart.roundToPx() + measurer.measure(build, Type.caption, maxLines = 1, softWrap = false).size.width <= constraints.maxWidth }
          }
          Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
                Image(
                    painterResource(R.drawable.ic_csqtt_logo), contentDescription = stringResource(R.string.brand_name),
                    modifier = Modifier.size(91.dp, 22.dp),
                )
                Text(
                    stringResource(R.string.brand_version, version), style = Type.version, color = colors.accentText,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 1.dp),
                )
            }
            if (fits) Text(build, style = Type.caption, color = colors.muted, modifier = Modifier.padding(start = BuildStart))
          }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

/** How far «сборка SanityProtocol» stands in from the wordmark's box: under its first letter. */
private val BuildStart = 3.dp

/** What a tab's badge shows and what TalkBack says for it («2 новые ошибки», «нужен ваш выбор»). */
internal class TabBadge(val text: String, val warn: Boolean, val description: String)

/** The badge of something that runs. */
internal const val RUNNING_MARK = "…"

internal class BarItem(val label: String, val icon: ImageVector, val badge: TabBadge? = null)

/**
 * The tab bar: docked, labelled, the open tab tinted whole. Its labels follow the system font size up to 1.3×: five
 * of them share the width (F-Home360x2). On a phone held on its side the bar is lower (F-HomeLandscape).
 */
@Composable
internal fun BottomBar(items: List<BarItem>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    val low = LocalConfiguration.current.screenHeightDp < 480
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.3f))) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .background(colors.surface)
                .drawBehind { drawLine(colors.line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                // the system's bars and the cutout, not the keyboard: the bar stays at the bottom and the keyboard covers it
                .windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                )
                .padding(horizontal = 6.dp, vertical = if (low) 6.dp else 8.dp)
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { index, item ->
                val on = index == selected
                val ink = if (on) colors.accentText else colors.muted
                // with a badge the tab is read as «Логи, 2 новые ошибки», not as «Логи 2»
                val spoken = item.badge?.let { "${item.label}, ${it.description}" }
                // the tab's ground is clipped to its rounded shape; the badge is drawn beside it, not inside, so a wide
                // pill («99+» on a 360 dp screen) is whole
                Box(Modifier.weight(1f).padding(horizontal = 3.dp), contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = if (low) 52.dp else 64.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (on) colors.accentSoft else Color.Transparent)
                            .selectable(selected = on, role = Role.Tab, onClick = { onSelect(index) })
                            .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
                            .padding(vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(56.dp, 24.dp), contentAlignment = Alignment.Center) {
                                Icon(item.icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = ink)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(item.label, style = Type.tab, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    item.badge?.let { badge ->
                        CountPill(
                            badge.text, ink = if (badge.warn) colors.onWarn else colors.onAccent,
                            ground = if (badge.warn) colors.warn else colors.accent, least = 18.dp,
                            // the dots stand on the line's foot, a digit's middle is 0.3 of the size over them
                            raise = if (badge.text == RUNNING_MARK) 0.3f else 0f,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                // its left edge 6 dp right of the tab's middle, over the icon's corner, and its right
                                // edge never past the tab's own 3 dp of space, so it stays off the next tab
                                .layout { measurable, constraints ->
                                    val placed = measurable.measure(constraints)
                                    val fromMiddle = placed.width / 2 + 6.dp.roundToPx()
                                    val toEdge = (constraints.maxWidth - placed.width) / 2 + 3.dp.roundToPx()
                                    layout(placed.width, placed.height) { placed.place(minOf(fromMiddle, toEdge), 0) }
                                }
                                // the tab says it already («Логи, 2 новые ошибки»)
                                .clearAndSetSemantics {},
                        )
                    }
                }
            }
        }
    }
}
