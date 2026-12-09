package com.csqtt.client.ui

import com.csqtt.client.ui.routes.AppItem
import com.csqtt.client.ui.routes.appsShown
import org.junit.Assert.assertEquals
import org.junit.Test

/** M-102: «Приложения» lists the chosen first, then by name; the system's apps only when asked for or chosen. */
class AppListOrderingTest {
    private val apps = listOf(
        AppItem("Telegram", "org.telegram.messenger", isSystem = false),
        AppItem("Банк", "com.example.bank", isSystem = false),
        AppItem("Chrome", "com.android.chrome", isSystem = true),
        AppItem("Settings", "com.android.settings", isSystem = true),
        AppItem("avito", "com.avito.android", isSystem = false),
    )

    private fun names(list: List<AppItem>) = list.map { it.name }

    @Test fun theChosenComeFirstAndTheRestByName() {
        assertEquals(listOf("Telegram", "avito", "Банк"), names(appsShown(apps, "", setOf("org.telegram.messenger"), showSystem = false)))
    }

    @Test fun theSystemsAppsOnlyWhenAskedForOrChosen() {
        assertEquals(listOf("avito", "Chrome", "Settings", "Telegram", "Банк"), names(appsShown(apps, "", emptySet(), showSystem = true)))
        // a chosen system app is never hidden: what is chosen can always be unticked
        assertEquals(listOf("Chrome", "avito", "Telegram", "Банк"), names(appsShown(apps, "", setOf("com.android.chrome"), showSystem = false)))
    }

    @Test fun theSearchReadsTheNameAndThePackage() {
        assertEquals(listOf("Chrome", "Settings"), names(appsShown(apps, "com.android", emptySet(), showSystem = true)))
        assertEquals(listOf("Банк"), names(appsShown(apps, " банк ", emptySet(), showSystem = false)))
    }
}
