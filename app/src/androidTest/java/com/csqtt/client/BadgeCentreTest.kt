package com.csqtt.client

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.csqtt.client.ui.components.BarItem
import com.csqtt.client.ui.components.BottomBar
import com.csqtt.client.ui.components.TabBadge
import com.csqtt.client.ui.design.CsqTheme
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.LightPalette
import com.csqtt.client.ui.share.CableIcon
import com.csqtt.client.ui.share.ShareIcon
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A tab's badge (card p3-share-small; the operator, 2026-12-25: «the connected count is not in the center of the circle»): the
 * middle of what is drawn against the middle of its circle. And the sharing icons, which have none.
 */
@RunWith(AndroidJUnit4::class)
class BadgeCentreTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private companion object {
        const val STAGE = "stage"
        val FONTS = listOf(0.85f, 1f, 1.3f)
        const val ACROSS = 1f
        const val DOWN = 0.75f
    }

    private fun far(a: Color, b: Color): Float = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

    /** How far the ink's middle is from the middle of the pill of [fill], in dp, across and down. */
    private fun off(map: PixelMap, density: Float, fill: Color, ink: Color): Pair<Float, Float> {
        var left = map.width; var top = map.height; var right = -1; var bottom = -1
        for (y in 0 until map.height) for (x in 0 until map.width) if (far(map[x, y], fill) < 0.01f) {
            left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
        }
        assertTrue("no pill is drawn", right > left && bottom > top)
        val middle = (left + right) / 2f to (top + bottom) / 2f
        // at most this far from the line between the two round ends' middles
        val half = (bottom - top + 1) / 2f
        val inside = half - density
        val reach = maxOf(0f, (right - left + 1) / 2f - half)
        var inkLeft = map.width; var inkTop = map.height; var inkRight = -1; var inkBottom = -1
        for (y in top..bottom) for (x in left..right) {
            if (hypot(maxOf(0f, abs(x - middle.first) - reach), y - middle.second) > inside) continue
            if (far(map[x, y], ink) >= far(map[x, y], fill)) continue
            inkLeft = minOf(inkLeft, x); inkRight = maxOf(inkRight, x); inkTop = minOf(inkTop, y); inkBottom = maxOf(inkBottom, y)
        }
        assertTrue("nothing is written in the pill", inkRight >= inkLeft && inkBottom >= inkTop)
        return ((inkLeft + inkRight) / 2f - middle.first) / density to ((inkTop + inkBottom) / 2f - middle.second) / density
    }

    private fun check(what: String, off: Pair<Float, Float>, wrong: MutableList<String>) {
        val said = "%s: %.2f dp across, %.2f dp down".format(what, off.first, off.second)
        android.util.Log.i("BadgeCentreTest", said)
        if (abs(off.first) > ACROSS || abs(off.second) > DOWN) wrong += said
    }

    /** The operator, 2027-01-02: «No more icons backgrounds there […] colour the icon, not the background. Blue or amber». */
    @Test
    fun theSharingIconsAreColouredWithNoGround() {
        val looks = listOf<Triple<String, Color, @Composable () -> Unit>>(
            Triple("sharing", LightPalette.accentText) { ShareIcon(ShareLook.On(12), {}, {}) },
            Triple("a hotspot past the VPN", LightPalette.warn) { ShareIcon(ShareLook.Outside, {}, {}) },
            Triple("a computer in the VPN", LightPalette.accentText) { CableIcon(CableLook.Vpn, {}) },
            Triple("a computer past the VPN", LightPalette.warn) { CableIcon(CableLook.Past, {}) },
        )
        var at by mutableStateOf(0)
        compose.setContent { CsqTheme("light") { Box(Modifier.testTag(STAGE).background(LightPalette.bg).padding(24.dp)) { looks[at].third() } } }
        for ((n, look) in looks.withIndex()) {
            at = n
            compose.waitForIdle()
            val map = compose.onNodeWithTag(STAGE).captureToImage().toPixelMap()
            var ink = 0; var bare = 0
            for (y in 0 until map.height) for (x in 0 until map.width) {
                if (far(map[x, y], look.second) < 0.01f) ink++
                if (far(map[x, y], LightPalette.bg) < 0.01f) bare++
            }
            assertTrue("${look.first}: nothing in its colour", ink > 0)
            // thin lines: a ground of 44 dp would take a fifth of this square
            assertTrue("${look.first}: $bare of ${map.width * map.height} are bare", bare > map.width * map.height * 0.9)
        }
    }

    @Test
    fun aTabsBadgeIsInTheMiddleOfItsPill() {
        var text by mutableStateOf("1")
        var font by mutableStateOf(1f)
        val density = compose.density.density
        compose.setContent {
            CsqTheme("light") {
                CompositionLocalProvider(LocalDensity provides Density(density, font)) {
                    Box(Modifier.testTag(STAGE).background(LightPalette.bg).width(360.dp)) {
                        BottomBar(listOf(BarItem("Главная", Icons.hotspot), BarItem("Логи", Icons.server, TabBadge(text, warn = true, description = ""))), selected = 0, onSelect = {})
                    }
                }
            }
        }
        val wrong = mutableListOf<String>()
        for (f in FONTS) for (t in listOf("1", "9", "12", "99+", "!", "…")) {
            font = f; text = t
            compose.waitForIdle()
            val map = compose.onNodeWithTag(STAGE).captureToImage().toPixelMap()
            check("«$t» at font $f", off(map, density, LightPalette.warn, LightPalette.onWarn), wrong)
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }
}
