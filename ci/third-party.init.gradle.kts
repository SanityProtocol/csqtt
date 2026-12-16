// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-lint-script: third-party.gradle.kts, beside this file, applied to :app for ci/third-party.sh's run alone. In the app's
// own build files it broke every release build: lint's release check (lintVitalAnalyzeRelease, which assembleRelease runs)
// walks the module's build scripts and crashed on it (a KotlinIllegalArgumentException in lint's script analysis; fork dev
// 37c1401..3c1d9df). Out here, no ordinary build and no lint ever sees it.
val thirdParty = checkNotNull(initscript.sourceFile) { "an init script read from a file" }.resolveSibling("third-party.gradle.kts")

gradle.afterProject {
    if (path == ":app") apply(from = thirdParty)
}
