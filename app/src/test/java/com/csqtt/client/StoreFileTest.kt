package com.csqtt.client

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Card p3-store-kill: the app killed between DataStore's delete of the settings file and its rename of the new one. */
class StoreFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val name = stringPreferencesKey("profile_name")
    private val file by lazy { File(folder.root, "settings.preferences_pb") }
    private val saved by lazy { File(folder.root, "settings.preferences_pb.tmp") }

    /** One process's store on [file]: [act] in it, then the process is gone. */
    private fun <T> process(act: suspend (androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> T): T = runBlocking {
        val job = Job()
        try {
            act(PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file })
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun save(value: String) = process { store -> store.edit { it[name] = value } }
    private fun read(): String? = process { store -> store.data.first()[name] }

    @Test
    fun aSaveCutBetweenDeleteAndRenameIsFinished() {
        save("Rig")
        assertTrue(file.renameTo(saved))   // what the kill leaves: the old file deleted, the new one still under its first name
        assertTrue(finishInterruptedSave(file))
        assertFalse(saved.exists())
        assertEquals("Rig", read())
    }

    @Test
    fun withTheFileInItsPlaceNothingIsTouched() {
        save("new")
        val new = file.readBytes()
        save("old")
        val before = file.readBytes()
        // killed while the .tmp was written, or once it was whole and the file not yet deleted: the last change alone is lost
        for (part in listOf(byteArrayOf(1, 2, 3), new)) {
            saved.writeBytes(part)
            assertFalse(finishInterruptedSave(file))
            assertArrayEquals(before, file.readBytes())
        }
        assertEquals("old", read())
    }

    @Test
    fun aFirstSaveCutShortStartsAnew() {
        save("Rig")
        val whole = file.readBytes()
        assertTrue(file.delete())
        for (part in listOf(ByteArray(0), whole.copyOf(whole.size - 1), whole.copyOf(1))) {
            saved.writeBytes(part)
            assertFalse(finishInterruptedSave(file))
            assertFalse(file.exists())
        }
        assertEquals(null, read())
        assertTrue(saved.delete() || !saved.exists())
        assertFalse(finishInterruptedSave(file))
    }
}
