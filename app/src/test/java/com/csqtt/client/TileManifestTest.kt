package com.csqtt.client

import android.service.quicksettings.Tile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Card p3-samsung-tile: One UI took a tile that names SEM_DEFAULT_TILE_NAME for one of Samsung's own and, as it named no
 * Samsung platform version, showed every state the app sent as unavailable and dropped the tap (One UI's
 * CustomTile.applyTileState and handleClick). No emulator runs that code: the manifest is held here.
 */
class TileManifestTest {
    private val manifest = File(listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }, "AndroidManifest.xml").readText()

    @Test
    fun `the app declares no Samsung-only tile key`() {
        assertFalse(Regex("""android:name="android\.service\.quicksettings\.SEM_""").containsMatchIn(manifest))
    }

    @Test
    fun `the tile stays an active one`() {
        val tile = manifest.substringAfter("android:name=\".QuickToggleTileService\"").substringBefore("</service>")
        assertTrue(tile.contains("android:name=\"android.service.quicksettings.ACTIVE_TILE\""))
    }

    @Test
    fun `the log says the tile's state in words`() {
        assertEquals("включена", tileWord(Tile.STATE_ACTIVE))
        assertEquals("выключена", tileWord(Tile.STATE_INACTIVE))
        assertEquals("недоступна", tileWord(Tile.STATE_UNAVAILABLE))
    }
}
