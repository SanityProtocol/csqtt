package com.csqtt.client.ui.legacy

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.ui.legacy.dialogs.ImportExportDialog

/**
 * Classic's import/export button in the shell's header, and its dialog: what is left of classic's toolbar since «Настройки»
 * became the shell's screen (P3 B6a-2). Card B6a-3 moves import and export into «Настройки» and deletes this file.
 */
@Composable
fun FloatingToolbar(settingsStore: SettingsStore) {
    var showImportExportDialog by rememberSaveable { mutableStateOf(false) }
    val tint = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color.White else Color.Black
    IconButton(onClick = { showImportExportDialog = true }, modifier = Modifier.size(38.dp)) {
        Icon(
            painter = painterResource(id = R.drawable.ic_import_export),
            contentDescription = "Импорт и экспорт конфигурации",
            modifier = Modifier.size(24.dp),
            tint = tint,
        )
    }
    if (showImportExportDialog) {
        ImportExportDialog(settingsStore = settingsStore, onDismissRequest = { showImportExportDialog = false })
    }
}
