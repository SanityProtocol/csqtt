package com.csqtt.client

/**
 * «Импорт и экспорт настроек»'s parts (P3 B6a-3; M-42; the operator, 2026-11-25 evening): «Все профили (полная копия)» is
 * the master of the four — checked when all four are, unchecked when none is, «—» between. All four = the full copy
 * ([StoreBackup]): every profile, VPS record and backed-up setting; fewer = those parts of the open profile
 * (SettingsStore.exportConfigJson), as classic's file.
 */
internal data class BackupParts(
    val tunnel: Boolean = true,
    val deploy: Boolean = true,
    val routes: Boolean = true,
    val settings: Boolean = true,
) {
    val all: Boolean get() = tunnel && deploy && routes && settings
    val none: Boolean get() = !tunnel && !deploy && !routes && !settings

    /** The master's mark: true, false, or null for «—». */
    val master: Boolean? get() = if (all) true else if (none) false else null

    /** A tap on the master: «—» or unchecked checks all four, checked clears them. */
    fun masterTapped(): BackupParts = if (all) BackupParts(false, false, false, false) else BackupParts()
}
