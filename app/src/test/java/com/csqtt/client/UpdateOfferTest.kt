package com.csqtt.client

import com.csqtt.client.ui.settings.releaseDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** The update dialog's release (P3 B6b-2, F-Update): what is kept of an offer, the notes' line, the day. */
class UpdateOfferTest {
    @Test
    fun `an offer is kept whole and read back, and a broken one is none`() {
        val release = AppReleaseInfo("v2.6.1-beta1", "https://github.com/SanityProtocol/csqtt/releases/tag/v2.6.1-beta1",
            "2026-11-28T10:00:00Z", prerelease = true, notes = "исправления подключения через TCP")
        assertEquals(release, AppReleaseInfo.fromJson(release.toJson()))
        val withFile = release.copy(file = UpdateFile("a.apk", "https://github.com/a.apk", 36_251_288, "ab".repeat(32)))
        assertEquals(withFile, AppReleaseInfo.fromJson(withFile.toJson()))
        assertNull(AppReleaseInfo.fromJson(""))
        assertNull(AppReleaseInfo.fromJson("not json"))
        assertNull("no tag, no offer", AppReleaseInfo.fromJson("""{"url": "https://github.com/x"}"""))
        // a kept offer from a build that wrote only the two it had
        assertEquals(AppReleaseInfo("v2.6.1", "https://x"), AppReleaseInfo.fromJson("""{"tag": "v2.6.1", "url": "https://x"}"""))
    }

    @Test
    fun `the notes line is the first that says something, its marks gone`() {
        assertEquals("Исправления", releaseNotesLine("\n## Исправления\n- подключение через TCP\n"))
        assertEquals("csqtt 2.6.1: fixes for TCP", releaseNotesLine("**csqtt 2.6.1**: fixes for [TCP](https://example.org/x)"))
        assertEquals("panel: per_page kept", releaseNotesLine("- `panel`: per_page kept"))
        assertEquals("", releaseNotesLine(""))
        assertEquals("", releaseNotesLine("\n  \n"))
    }

    @Test
    // GitHub's null day and body: the JVM's org.json reads them as "" with or without the guard, Android's as «null» —
    // UpdateDialogSurvivesTest holds the guard on the phone (the review's F5b)
    fun `the feed carries the day, the flag and the body, and an offer takes them`() {
        val json = """[{"tag_name": "v2.6.1", "html_url": "https://github.com/SanityProtocol/csqtt/releases/tag/v2.6.1",
            "prerelease": true, "draft": false, "published_at": "2026-11-28T10:00:00Z", "body": "### Что исправлено\r\n- TCP",
            "assets": [{"name": "net.sanityprotocol.csqtt-2.6.1-arm64-v8a.apk"}]},
            {"tag_name": "v2.6.0", "html_url": "https://github.com/x", "published_at": null, "body": null, "assets": []}]"""
        val feed = parseReleaseFeed(json)!!
        assertEquals(
            AppReleaseInfo("v2.6.1", "https://github.com/SanityProtocol/csqtt/releases/tag/v2.6.1", "2026-11-28T10:00:00Z", true, "Что исправлено"),
            feed[0].offered(),
        )
        assertEquals("", feed[1].publishedAt)
        assertEquals("", feed[1].body)
    }

    @Test
    fun `the day reads in Russian, with the year only when it is not this one`() {
        val today = LocalDate.of(2026, 12, 11)
        assertEquals("28\u00A0ноября", releaseDay("2026-11-28T10:00:00Z", today, ZoneOffset.UTC))
        assertEquals("28\u00A0ноября\u00A02025", releaseDay("2025-11-28T10:00:00Z", today, ZoneOffset.UTC))
        // the phone's day, not GitHub's: late on the 28th in UTC is the 29th in Moscow
        assertEquals("29\u00A0ноября", releaseDay("2026-11-28T22:30:00Z", today, ZoneOffset.ofHours(3)))
        assertNull(releaseDay("", today, ZoneOffset.UTC))
        assertNull(releaseDay("yesterday", today, ZoneOffset.UTC))
    }

    @Test
    fun `a kept offer stands as the check would make it`() {
        val stable = AppReleaseInfo("v2.6.1", "https://x")
        val beta = AppReleaseInfo("v2.7.0-beta1", "https://x", prerelease = true)
        assertEquals(true, AppUpdates.keptOfferStands("v2.6.0", stable))
        assertEquals("the build caught up", false, AppUpdates.keptOfferStands("v2.6.1", stable))
        assertEquals("a beta for a beta build", true, AppUpdates.keptOfferStands("v2.6.1-beta1", beta))
        assertEquals("never a beta for a stable build (the review's F1)", false, AppUpdates.keptOfferStands("v2.6.1", beta))
    }

    @Test
    fun `the day never splits across lines`() {
        assertEquals("28\u00A0ноября", releaseDay("2026-11-28T10:00:00Z", LocalDate.of(2026, 12, 11), ZoneOffset.UTC))
    }
}
