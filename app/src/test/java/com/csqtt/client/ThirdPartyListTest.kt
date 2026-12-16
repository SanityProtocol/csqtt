package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Card p3-third-party: «Лицензии» reads assets/THIRD-PARTY.txt (ci/third-party.py's output; ci/test.sh's `third-party` suite
 * holds it to the tree). Here: the app's reading of it, on the real file and on a small one that has every kind of line.
 */
class ThirdPartyListTest {
    private fun repo(path: String): File = listOf(File(path), File("../$path")).first(File::exists)

    private val real by lazy { ThirdParty.parse(repo("app/src/main/assets/THIRD-PARTY.txt").readText()) }

    @Test
    fun `the real list reads whole - every component with its licence text, the count the file states`() {
        val text = repo("app/src/main/assets/THIRD-PARTY.txt").readText()
        val stated = Regex("built with the components below, (\\d+) of them").find(text)!!.groupValues[1].toInt()
        assertEquals(stated, real.size)
        val lines = text.lines().filter { it.startsWith("- ") }.map { it.removePrefix("- ").split(" · ").let { p -> "${p[0]}|${p[1]}" } }.toSet()
        assertEquals(lines, real.map { it.key }.toSet())
        for (c in real) {
            assertTrue(c.key, c.licences.isNotEmpty() && c.licences.all { it.text.isNotBlank() })
            assertTrue(c.key, c.where.isNotEmpty() && c.where.all { it == "app" || it == "server" })
        }
        assertTrue(real.any { "server" in it.where } && real.any { it.where == setOf("app") })
        assertEquals(real.sortedBy { it.name.lowercase() }.map { it.name }, real.map { it.name })
    }

    /** NOTICE's components, the code kept in this tree, and what the generator puts back by hand, are all in the list. */
    @Test
    fun `the list holds NOTICE's components and the tree's own third-party code`() {
        val notice = repo("NOTICE").readText()
        val listed = Regex("^- (\\S+) ", RegexOption.MULTILINE).findAll(notice).map { it.groupValues[1] }.toList()
        val names = real.map { it.name.substringBeforeLast(' ') }.toSet()
        for (name in listed + listOf("Gooby", "Lucide", "Rust standard library", "musl", "libyuv")) assertTrue(name, name in names)
        val gooby = real.single { it.name.startsWith("Gooby ") }
        assertTrue("Gooby's NOTICE ships", gooby.notices.single().contains("Gooby"))
        val bc = real.single { it.name.startsWith("org.bouncycastle:bcprov-jdk18on ") }
        assertTrue("Bouncy Castle's licence, which the APK's packaging drops", bc.licences.single().lines.any { "Bouncy Castle" in it })
    }

    @Test
    fun `a small list - own wordings, a NOTICE, notes, a component under two licences, the combined group`() {
        val text = """
            |CSQTT: third-party components
            |
            |Header text.
            |
            |# MIT License · 3
            |- alpha 1.0 · crates.io · app, server
            |    Copyright (c) 2020 Alpha
            |- beta 2.0 · Maven · app
            |    Copyright (c) 2021 Beta
            |    (its own wording, below)
            |- gamma 0.1 · crates.io · server
            |    Note: the crate carries no licence file
            |= MIT License
            |    Permission is hereby granted.
            |
            |    THE SOFTWARE IS PROVIDED "AS IS".
            |= beta 2.0
            |    Copyright (c) 2021 Beta
            |
            |    Permission is hereby granted, in other words.
            |
            |# Apache License 2.0 · 1
            |- alpha 1.0 · crates.io · app, server
            |    (its NOTICE, below)
            |= Apache License 2.0
            |    Apache License
            |= NOTICE of alpha 1.0
            |    Alpha's notice.
            |
            |# Several licences in one file · 1
            |- delta 3.0 · crates.io · app
            |    Licences: Apache License 2.0, ISC License
            |    (its licence files, below)
            |= delta 3.0
            |    LICENSE:
            |
            |    Both texts.
            |""".trimMargin()
        val list = ThirdParty.parse(text)
        assertEquals(listOf("alpha 1.0", "beta 2.0", "delta 3.0", "gamma 0.1"), list.map { it.name })
        val alpha = list[0]
        assertEquals(setOf("app", "server"), alpha.where)
        assertEquals(listOf("MIT License", "Apache License 2.0"), alpha.licences.map { it.title })
        assertEquals(listOf("Copyright (c) 2020 Alpha"), alpha.licences[0].lines)
        assertEquals("Permission is hereby granted.\n\nTHE SOFTWARE IS PROVIDED \"AS IS\".", alpha.licences[0].text)
        assertEquals(listOf("Alpha's notice."), alpha.notices)
        val beta = list[1]
        assertEquals("Copyright (c) 2021 Beta\n\nPermission is hereby granted, in other words.", beta.licences.single().text)
        assertEquals(listOf("Copyright (c) 2021 Beta"), beta.licences.single().lines)
        assertEquals("LICENSE:\n\nBoth texts.", list[2].licences.single().text)
        assertEquals(ThirdParty.SEVERAL, list[2].licences.single().title)
        assertEquals(listOf("Apache License 2.0", "ISC License"), list[2].licences.single().includes)
        assertEquals(emptyList<String>(), list[2].licences.single().lines)
        // a licence inside a file of several finds it (the operator, 2026-12-16: «Yes, in this card»)
        assertEquals(listOf("alpha 1.0", "delta 3.0"), ThirdParty.filter(list, "apache").map { it.name })
        val gamma = list[3]
        assertEquals(listOf("the crate carries no licence file"), gamma.notes)
        assertEquals(emptyList<String>(), gamma.licences.single().lines)
        assertEquals("Permission is hereby granted.\n\nTHE SOFTWARE IS PROVIDED \"AS IS\".", gamma.licences.single().text)
    }

    @Test
    fun `the search finds a name or a licence, any case, and a blank one keeps everything`() {
        assertEquals(real, ThirdParty.filter(real, "  "))
        val tokio = ThirdParty.filter(real, "TOKIO")
        assertTrue(tokio.isNotEmpty() && tokio.all { "tokio" in it.name.lowercase() })
        val unicode = ThirdParty.filter(real, "unicode license")
        assertTrue(unicode.isNotEmpty() && unicode.all { c -> c.licences.any { it.title == "Unicode License v3" } || "unicode license" in c.name.lowercase() })
        assertEquals(emptyList<ThirdPartyComponent>(), ThirdParty.filter(real, "no-such-component-anywhere"))
        // «MIT» finds every component under the MIT License, and those whose one file carries it among others (aws-lc-sys,
        // Lucide; ring is named by its own licences, Apache-2.0 and ISC, not MIT), «Apache» likewise (ring, aws-lc-sys)
        val mit = ThirdParty.filter(real, "MIT").map { it.name }
        assertTrue(listOf("aws-lc-sys 0.44.0", "Lucide (icons)").all { it in mit } && "ring 0.17.14" !in mit)
        assertEquals(real.count { c -> c.licences.any { it.title == "MIT License" || "MIT License" in it.includes } }, mit.size)
        val apache = ThirdParty.filter(real, "apache").map { it.name }
        assertTrue(listOf("ring 0.17.14", "aws-lc-sys 0.44.0").all { it in apache } && "Lucide (icons)" !in apache)
    }
}
