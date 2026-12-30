package com.csqtt.client

import androidx.datastore.preferences.core.PreferencesFileSerializer
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Card p3-store-kill: DataStore (1.2.1) saves into «<file>.tmp» and then moves it over [file], and on Android 8 and later that
 * move deletes [file] first and renames after (Files.move without ATOMIC_MOVE). The app killed between the two leaves no
 * [file]: the next start took that for a new app and saved an empty store, every profile and setting gone. The new state is
 * whole in the .tmp by then, so it is put in its place. Called before the store's first read, once a process.
 *
 * A .tmp that cannot be read to its end is a first save cut short: with no [file] before it there is nothing to bring back.
 */
internal fun finishInterruptedSave(file: File): Boolean {
    val saved = File(file.path + ".tmp")
    if (file.exists() || !saved.exists()) return false
    val whole = runCatching { runBlocking { saved.inputStream().use { PreferencesFileSerializer.readFrom(it) } } }.getOrNull()
    return whole != null && whole.asMap().isNotEmpty() && saved.renameTo(file)
}
