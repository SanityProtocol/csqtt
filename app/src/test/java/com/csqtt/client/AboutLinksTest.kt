package com.csqtt.client

import com.csqtt.client.ui.settings.reflowLicence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every outside link of the app is ours or amurcanov's profile (P3 B6b-1; the operator, 2026-11-26: our channel, no
 * donations): «О приложении» and «Что нового» open only these, by name, and nothing in the app names amurcanov's channel.
 */
class AboutLinksTest {
    private fun source(path: String): File = listOf(File("app/src/main/java/com/csqtt/client/$path"), File("src/main/java/com/csqtt/client/$path"))
        .first(File::isFile)

    @Test
    fun `the links are ours`() {
        val links = CsqttConstants.Links::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .associate { it.isAccessible = true; it.name to it.get(null) as String }
        assertEquals(
            mapOf(
                "RELEASES" to "https://github.com/SanityProtocol/csqtt/releases",
                "ISSUES" to "https://github.com/SanityProtocol/csqtt/issues",
                "NEW_ISSUE" to "https://github.com/SanityProtocol/csqtt/issues/new",
                "REPOSITORY" to "https://github.com/SanityProtocol/csqtt",
                "SANITY_PROFILE" to "https://github.com/SanityProtocol",
                "DEVELOPER_PROFILE" to "https://github.com/amurcanov",
                "TELEGRAM" to "https://t.me/swgPanel",
                "TELEGRAM_HANDLE" to "t.me/swgPanel",
            ),
            links,
        )
    }

    @Test
    fun `the about screens open the links by name and the app names no other channel`() {
        val about = source("ui/settings/AboutScreens.kt").readText()
        assertTrue("a literal address in «О приложении»", !about.contains("https://") && !about.contains("t.me/"))
        val root = source("Constants.kt").parentFile!!
        val strays = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readText().let { it.contains("amurcanov_telegram") || Regex("t\\.me/(?!swgPanel)").containsMatchIn(it) } }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), strays)
    }

    @Test
    fun `a licence reads as running text, its items on lines of their own`() {
        val file = "PolyForm Noncommercial License 1.0.0\nhttps://polyformproject.org/licenses/noncommercial/1.0.0\n" +
            "Required Notice: Copyright 2026 amurcanov.\nRequired Notice: Commercial use of CSQTT requires a separate\n" +
            "   written license.\n\n\n   1. Definitions.\n\n      \"License\" shall mean the terms\n      and conditions.\n"
        assertEquals(
            "PolyForm Noncommercial License 1.0.0\nhttps://polyformproject.org/licenses/noncommercial/1.0.0\n" +
                "Required Notice: Copyright 2026 amurcanov.\nRequired Notice: Commercial use of CSQTT requires a separate written license.\n\n" +
                "1. Definitions.\n\n\"License\" shall mean the terms and conditions.",
            reflowLicence(file),
        )
    }
}
