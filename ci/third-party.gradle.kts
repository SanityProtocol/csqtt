// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-third-party: what the release APK packs from Maven, for ci/third-party.py; ci/third-party.sh runs it, no build
// depends on it — applied to :app by third-party.init.gradle.kts for that run alone, never by the app's own build files (card
// p3-lint-script: lint's release check walks the module's build scripts and crashed on this one). thirdPartyAndroid: every library of releaseRuntimeClasspath, with the licences its POM names (or the nearest
// parent POM that names any) and the licence and notice files its jar or aar carries, an aar's classes.jar included:
// app/build.gradle.kts drops some of those from the APK (packaging.resources.excludes), and an Apache-2.0 NOTICE must still
// ship. Written to build/third-party/android.json, sorted, so two runs write the same bytes.

import groovy.json.JsonOutput
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.w3c.dom.Element

// AGP creates the variant's configurations after this script runs: looked up when a task is configured
fun releaseRuntime() = configurations.getByName("releaseRuntimeClasspath")

tasks.register("thirdPartyAndroid") {
    notCompatibleWithConfigurationCache("resolves each library's POM and its parents' while it runs")
    val handler = dependencies
    val runtime = releaseRuntime()
    val out = layout.buildDirectory.file("third-party/android.json")
    outputs.file(out)
    outputs.upToDateWhen { false }
    doLast {
        val archives = runtime.incoming.artifactView { lenient(false) }.artifacts.artifacts
            .groupBy({ it.id.componentIdentifier }, { it.file })
        val modules = runtime.incoming.resolutionResult.allComponents
            .mapNotNull { it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier }
            .sortedBy { "${it.group}:${it.module}:${it.version}" }
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isNamespaceAware = false
        }
        fun pomOf(group: String, module: String, version: String): Element? =
            handler.createArtifactResolutionQuery().forModule(group, module, version)
                .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java).execute()
                .resolvedComponents.flatMap { it.getArtifacts(MavenPomArtifact::class.java) }
                .filterIsInstance<org.gradle.api.artifacts.result.ResolvedArtifactResult>().firstOrNull()
                ?.file?.let { factory.newDocumentBuilder().parse(it).documentElement }
        fun Element.child(name: String): Element? =
            (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().firstOrNull { it.tagName == name }
        fun Element.children(name: String): List<Element> =
            (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == name }
        fun Element.text(name: String): String? = child(name)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        val licenceFile = Regex("(?i)^(LICEN[CS]E|NOTICE|COPYING|COPYRIGHT|AL2\\.0|LGPL2\\.1)([._-].*)?$")
        fun licenceFiles(file: File): Map<String, String> {
            val found = sortedMapOf<String, String>()
            fun walk(prefix: String, zip: ZipInputStream) {
                generateSequence { zip.nextEntry }.forEach { entry ->
                    val name = entry.name
                    when {
                        entry.isDirectory -> Unit
                        name.endsWith(".jar") && !name.contains('/') -> walk("$prefix$name!/", ZipInputStream(zip.readBytes().inputStream()))
                        licenceFile.matches(name.substringAfterLast('/')) && (name.startsWith("META-INF/") || !name.contains('/')) ->
                            found["$prefix$name"] = zip.readBytes().toString(Charsets.UTF_8)
                    }
                }
            }
            if (file.extension == "jar" || file.extension == "aar") ZipInputStream(file.inputStream().buffered()).use { walk("", it) }
            return found
        }
        val libraries = modules.map { id ->
            val pom = pomOf(id.group, id.module, id.version)
            var licences: List<Map<String, String?>> = emptyList()
            var licencesFrom: String? = null
            var at = pom
            var hops = 0
            while (at != null && hops < 6) {
                val named = at.child("licenses")?.children("license").orEmpty().map { mapOf("name" to it.text("name"), "url" to it.text("url")) }
                if (named.isNotEmpty()) {
                    licences = named
                    licencesFrom = if (hops == 0) null else at.let { "${it.text("groupId") ?: it.child("parent")?.text("groupId")}:${it.text("artifactId")}:${it.text("version") ?: it.child("parent")?.text("version")}" }
                    break
                }
                val parent = at.child("parent") ?: break
                at = pomOf(parent.text("groupId")!!, parent.text("artifactId")!!, parent.text("version")!!)
                hops++
            }
            val files = archives[id].orEmpty()
            linkedMapOf(
                "group" to id.group, "name" to id.module, "version" to id.version,
                "title" to pom?.text("name"), "url" to pom?.text("url"),
                "organization" to pom?.child("organization")?.text("name"),
                "licences" to licences, "licences_from" to licencesFrom,
                "archives" to files.map { it.name }.sorted(),
                "files" to files.sortedBy { it.name }.flatMap { f -> licenceFiles(f).map { (name, text) -> mapOf("archive" to f.name, "path" to name, "text" to text) } },
            )
        }
        out.get().asFile.apply { parentFile.mkdirs() }.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("libraries" to libraries))) + "\n")
        logger.lifecycle("thirdPartyAndroid: ${libraries.size} libraries → ${out.get().asFile}")
    }
}
