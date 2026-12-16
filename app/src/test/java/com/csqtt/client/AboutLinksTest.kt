package com.csqtt.client

import com.csqtt.client.ui.settings.reflowLicence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The app's own links (P3 B6b-1; the operator, 2026-11-26: our channel, no donations): `CsqttConstants.Links` is ours and
 * amurcanov's profile, «О приложении» and «Что нового» open only those, by name, and nothing in the app names a Telegram
 * channel but ours. Also «Лицензии»'s reflow and the report's size.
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

    private fun assets(): File = listOf(File("app/src/main/assets/licenses"), File("src/main/assets/licenses")).first(File::isDirectory)

    @Test
    fun `the shipped licences lose no word, and their notices keep their header lines`() {
        val files = assets().listFiles()!!.sortedBy { it.name }
        assertEquals(14, files.size)
        for (file in files) {
            val text = file.readText()
            val words = { t: String -> t.split(Regex("\\s+")).filter(String::isNotEmpty).sorted() }
            assertEquals(file.name, words(text), words(reflowLicence(text)))
        }
        // a component's licence opens with its name and version, where it comes from and its licence, each on its own line,
        // and keeps its copyright line (card p3-prepublish)
        for (file in files.filter { it.name.endsWith("-LICENSE") && !it.name.startsWith("CSQTT") }) {
            val text = reflowLicence(file.readText())
            assertTrue(file.name, text.contains("\nUpstream source: ") && text.contains("\nLicense: ") && text.contains("\nCopyright "))
        }
        val gooby = reflowLicence(File(assets(), "Gooby-NOTICE.txt").readText())
        assertTrue(gooby, Regex("\n-{3,}\nSource: ").containsMatchIn(gooby))
    }

    /**
     * «Gooby-NOTICE.txt» → «Gooby · NOTICE», «primp-rustls-LICENSE» → «primp-rustls · LICENSE»: a component's own name keeps its
     * hyphens (card p3-prepublish). «Лицензии» shows the generated list since card p3-third-party; NOTICE's names are read here.
     */
    private fun licenceHeading(file: String): String =
        file.removeSuffix(".txt").let { name -> name.lastIndexOf('-').let { if (it > 0) "${name.take(it)} · ${name.drop(it + 1)}" else name } }

    private fun repo(path: String): File = listOf(File(path), File("../$path")).first(File::exists)

    /**
     * Card p3-prepublish: NOTICE and the app's «Лицензии» agree both ways — every component the app ships a licence for is
     * named in NOTICE, every component NOTICE lists ships its licence, and every crate vendored in rust-client/vendor is
     * listed in NOTICE and carries its licence beside it.
     */
    @Test
    fun `NOTICE and the shipped licences name the same components, every vendored crate among them`() {
        val notice = repo("NOTICE").readText()
        val shipped = assets().list()!!.toSet()
        val named = { name: String -> Regex("(?<![\\w-])${Regex.escape(name)}(?![\\w-])").containsMatchIn(notice) }
        for (component in shipped.map { licenceHeading(it).substringBefore(" · ") }.toSet() - "CSQTT") assertTrue(component, named(component))
        val listed = Regex("^- (\\S+) ", RegexOption.MULTILINE).findAll(notice).map { it.groupValues[1] }.toList()
        assertEquals(emptyList<String>(), listed.filterNot { "$it-LICENSE" in shipped })
        val vendored = repo("rust-client/vendor").listFiles()!!.filter(File::isDirectory)
        assertTrue(vendored.size >= 5)
        for (crate in vendored) {
            assertTrue(crate.name, crate.name in listed)
            // the app ships the crate's own licence text, as it lies beside it, under the app's header (primp's had a
            // copyright line of its own making)
            val shipped = File(assets(), "${crate.name}-LICENSE").readText().substringAfter("\n\n")
            assertTrue(crate.name, crate.listFiles()!!.filter { it.name.startsWith("LICENSE") }.any { it.readText() == shipped })
        }
    }

    @Test
    fun `the report fits an issue, its newest records kept`() {
        val entries = (1..500L).map { LogEntry(it, 1_765_000_000_000L + it * 1000, "core", "запись $it " + "x".repeat(200)) }
        val export = { e: List<LogEntry> -> LogText.export(e, "HEADER") }
        val report = supportReport("DEVICE", entries, limit = 20_000, export = export)
        assertTrue(report.length <= 20_000)
        assertTrue(report.startsWith("DEVICE\n\n"))
        assertTrue("the note of what was left out", report.contains("ранние записи лога не вошли"))
        assertTrue("the newest record", report.contains("запись 500 "))
        assertFalse("the oldest record", report.contains("запись 1 "))
        // as many of the newest as fit: the room used to within a couple of records (~220 characters each; the verify's V2)
        assertTrue("${report.length}", report.length > 20_000 - 2 * 230)
        val small = supportReport("DEVICE", entries.takeLast(3), limit = 20_000, export = export)
        assertFalse(small.contains("не вошли"))
        assertTrue(small.contains("запись 498 ") && small.contains("запись 500 "))
    }
}
