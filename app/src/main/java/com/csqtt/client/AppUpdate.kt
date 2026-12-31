package com.csqtt.client

import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

const val UPDATE_CHECK_NEVER = CsqttConstants.Update.CHECK_NEVER
const val DEFAULT_UPDATE_CHECK_INTERVAL_HOURS = CsqttConstants.Update.DEFAULT_CHECK_INTERVAL_HOURS

private const val UPDATE_LOG_TAG = CsqttConstants.General.APP_NAME
private const val GITHUB_API_RATE_LIMIT_FALLBACK_MS = CsqttConstants.Timeouts.UPDATE_RATE_LIMIT_COOLDOWN_MS

internal val UPDATE_AGENT = "CSQTTAndroid/${BuildConfig.VERSION_NAME}"

@Volatile
private var githubApiCooldownUntilMs = 0L

/** M-91: how long GitHub's API is still refusing this address (403/429), 0 when it is not. */
fun updateCooldownRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
    (githubApiCooldownUntilMs - nowMs).coerceAtLeast(0L)

fun updateIntervalHoursToMillis(hours: Int): Long? = when {
    hours <= 0 -> null
    else -> hours * 60L * 60L * 1000L
}

/**
 * How long to wait before the next automatic update check: 0 when one is due. Counted from the last check, so the UI
 * (rebuilt on every return to the foreground) does not check each time it starts. A last check in the future (the clock
 * was set back) counts as due, so a wrong clock cannot stop the checks for days.
 */
fun updateCheckDelayMs(nowMs: Long, lastCheckMs: Long, intervalMs: Long): Long = when {
    lastCheckMs <= 0L || lastCheckMs > nowMs -> 0L
    else -> (lastCheckMs + intervalMs - nowMs).coerceAtLeast(0L)
}

/**
 * A release offered to the user (F-Update): its tag and page, the day it was published (GitHub's `published_at`, as
 * given), whether it is a prerelease, its notes' first line (P3 B6b-2), and the APK of it for this phone, null when the
 * feed names none that can be checked. Kept in the store while it waits for an answer ([toJson] / [fromJson]), so a process
 * death does not lose the question, and GitHub's hourly limit does not stop a download once it was offered.
 */
data class AppReleaseInfo(
    val versionTag: String,
    val releaseUrl: String,
    val publishedAt: String = "",
    val prerelease: Boolean = false,
    val notes: String = "",
    val file: UpdateFile? = null,
) {
    val version: String get() = versionTag.removePrefix("v")

    fun toJson(): String = JSONObject()
        .put("tag", versionTag).put("url", releaseUrl).put("published", publishedAt).put("prerelease", prerelease).put("notes", notes)
        .apply { file?.let { put("file", JSONObject().put("name", it.name).put("url", it.url).put("size", it.size).put("sha256", it.sha256)) } }
        .toString()

    companion object {
        /** A kept offer, or null for none or one this build cannot read. */
        fun fromJson(text: String): AppReleaseInfo? = runCatching {
            if (text.isBlank()) return null
            val json = JSONObject(text)
            AppReleaseInfo(
                versionTag = json.getString("tag").takeIf { it.isNotBlank() } ?: return null,
                releaseUrl = json.getString("url").takeIf { it.isNotBlank() } ?: return null,
                publishedAt = json.optString("published"),
                prerelease = json.optBoolean("prerelease"),
                notes = json.optString("notes"),
                file = json.optJSONObject("file")?.let {
                    updateFile(it.optString("name"), it.optString("url"), it.optLong("size"), it.optString("sha256"))
                },
            )
        }.getOrNull()
    }
}

/**
 * The line under a release's version in the dialog: the first line of its notes that says something, its Markdown marks
 * gone (a heading's «#», a list's «-», emphasis, a link's address), one line; empty for notes that have none. Our
 * release notes open with their summary (P6 writes them so).
 */
internal fun releaseNotesLine(body: String): String = body.lineSequence()
    .map { line ->
        line.trim()
            .replace(Regex("^(#+|[-*+>]|\\d+[.)])\\s+"), "")
            .replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
            .replace(Regex("\\*{1,3}|`+|__"), "")
            .trim()
    }
    .firstOrNull { it.isNotEmpty() }
    .orEmpty()

/** A file of a release: its size and its `digest` («sha256:…») are GitHub's own, none in a release of before 2025. */
internal data class FeedAsset(val name: String, val url: String = "", val size: Long = 0, val digest: String = "")

/** One release of our feed, as GitHub's releases list gives it (M-91). */
internal data class FeedRelease(
    val tag: String,
    val url: String,
    val prerelease: Boolean,
    val draft: Boolean,
    val assets: List<FeedAsset>,
    val publishedAt: String = "",
    val body: String = "",
)

/**
 * A version as our tags and builds write it: `2.6.0`, `v2.6.1-beta2`, `2.7.0-rc1`. A prerelease (alpha < beta < rc)
 * sorts below its release; any other suffix (the fork test's `-fork-test.3`) is not read.
 */
internal data class AppVersion(val numbers: List<Int>, val stage: Int, val stageNumber: Int) : Comparable<AppVersion> {
    val isPrerelease: Boolean get() = stage < RELEASE

    override fun compareTo(other: AppVersion): Int {
        for (index in 0 until maxOf(numbers.size, other.numbers.size)) {
            val difference = numbers.getOrElse(index) { 0 }.compareTo(other.numbers.getOrElse(index) { 0 })
            if (difference != 0) return difference
        }
        if (stage != other.stage) return stage.compareTo(other.stage)
        return stageNumber.compareTo(other.stageNumber)
    }

    companion object {
        private const val RELEASE = 3
        private val STAGES = listOf("alpha", "beta", "rc")
        private val PATTERN = Regex("^v?(\\d+(?:\\.\\d+)*)(?:-(alpha|beta|rc)[.-]?(\\d+)?)?", RegexOption.IGNORE_CASE)

        fun parse(text: String): AppVersion? {
            val match = PATTERN.find(text.trim()) ?: return null
            val numbers = match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
            val stage = match.groupValues[2].lowercase().takeIf { it.isNotEmpty() }?.let(STAGES::indexOf) ?: RELEASE
            return AppVersion(numbers, stage, match.groupValues[3].toIntOrNull() ?: 0)
        }
    }
}

fun isNewerVersion(local: String, remote: String): Boolean {
    val remoteVersion = AppVersion.parse(remote) ?: return false
    val localVersion = AppVersion.parse(local) ?: return true
    return remoteVersion > localVersion
}

/** What the dialog offers of a release of the feed, with the APK for a phone of these [abis]. */
internal fun FeedRelease.offered(applicationId: String = "", abis: List<String> = emptyList()): AppReleaseInfo =
    AppReleaseInfo(tag, url, publishedAt, prerelease, releaseNotesLine(body), updateFileFor(assets, applicationId, abis))

/** GitHub's releases list, newest first, or null when it could not be read. */
internal fun parseReleaseFeed(json: String): List<FeedRelease>? {
    val array = runCatching { JSONArray(json) }.getOrNull() ?: return null
    return (0 until array.length()).mapNotNull { index ->
        val release = array.optJSONObject(index) ?: return@mapNotNull null
        val tag = release.optString("tag_name").trim()
        val url = release.optString("html_url").trim()
        if (tag.isEmpty() || url.isEmpty()) return@mapNotNull null
        val assets = release.optJSONArray("assets")
        FeedRelease(
            tag = tag,
            url = url,
            prerelease = release.optBoolean("prerelease"),
            draft = release.optBoolean("draft"),
            assets = (0 until (assets?.length() ?: 0)).mapNotNull { at ->
                assets?.optJSONObject(at)?.let {
                    FeedAsset(it.optString("name"), it.optString("browser_download_url"), it.optLong("size"),
                        it.optString("digest").takeUnless { _ -> it.isNull("digest") }.orEmpty())
                }
            },
            publishedAt = release.optString("published_at").takeUnless { release.isNull("published_at") }.orEmpty(),
            body = release.optString("body").takeUnless { release.isNull("body") }.orEmpty(),
        )
    }
}

/**
 * M-91: the newest release this build could install, newer or not (the caller compares), or null. Only a published
 * release carrying this app's own APK (an asset named `<application ID>-…apk`: our releases name them so at upload)
 * counts, so a release with server assets only, another app's APK and the fork test's build (another ID) never do; a
 * prerelease counts only for a prerelease build.
 */
internal fun pickLatest(feed: List<FeedRelease>, localVersion: String, applicationId: String): FeedRelease? {
    val local = AppVersion.parse(localVersion)
    return feed
        .filter { !it.draft && (!it.prerelease || local?.isPrerelease == true) }
        .filter { release -> release.assets.any { it.name.startsWith("$applicationId-") && it.name.endsWith(".apk") } }
        .mapNotNull { release -> AppVersion.parse(release.tag)?.let { release to it } }
        .maxByOrNull { (_, version) -> version }
        ?.first
}

/**
 * One request a check (M-91; before, up to four): our releases list → the newest release this build could install,
 * null when there is none, a failure when the list could not be read.
 */
suspend fun fetchLatestRelease(localVersion: String): Result<AppReleaseInfo?> = withContext(Dispatchers.IO) {
    val feed = fetchGitHubApi(CsqttConstants.Update.GITHUB_RELEASES_URL)?.let(::parseReleaseFeed)
        ?: return@withContext Result.failure(IllegalStateException("the releases list could not be read"))
    Result.success(pickLatest(feed, localVersion, BuildConfig.APPLICATION_ID)?.offered(BuildConfig.APPLICATION_ID, Build.SUPPORTED_ABIS.toList()))
}

private fun fetchGitHubApi(url: String): String? {
    if (System.currentTimeMillis() < githubApiCooldownUntilMs) return null
    // through the VPN while it is connected: where GitHub does not open without one, no update would ever be offered
    return askGitHubApi { setup -> TunnelDial.connect(URL(url), TunnelDial.UPDATE, setup = setup) }
}

/**
 * GitHub counts the requests of an address, and the VPN's is everybody's who uses it: its «too many» sends the question the direct
 * way, once. [connect] is asked for a connection the way it chooses.
 */
internal fun askGitHubApi(connect: (HttpURLConnection.() -> Unit) -> HttpURLConnection): String? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect {
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
            setRequestProperty("Pragma", "no-cache")
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", UPDATE_AGENT)
            connectTimeout = 8_000
            readTimeout = 8_000
        }

        val through = conn.usingProxy()
        val responseCode = conn.responseCode
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (responseCode in 200..299) {
            githubApiCooldownUntilMs = 0L
            response
        } else if ((responseCode == HttpURLConnection.HTTP_FORBIDDEN || responseCode == 429) && through) {
            TunnelDial.core?.say("dial_update_limit", "[СЕТЬ] ${TunnelDial.UPDATE}: напрямую (GitHub не принимает больше запросов с адреса сервера)", noVpn = false)
            val url = conn.url
            askGitHubApi { setup -> (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply(setup) }
        } else {
            noteGitHubApiCooldown(conn, responseCode, response)
            Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub API returned $responseCode ${response.take(300)}")
            null
        }
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub API request failed", e)
        null
    } finally {
        conn?.disconnect()
    }
}

private fun noteGitHubApiCooldown(conn: HttpURLConnection, responseCode: Int, response: String) {
    if (responseCode != HttpURLConnection.HTTP_FORBIDDEN && responseCode != 429) return
    val now = System.currentTimeMillis()
    val retryAfterUntil = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { now + it * 1000L }
    val rateLimitResetUntil = conn.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { it * 1000L }
    val fallbackUntil = now + if (response.contains("rate limit", ignoreCase = true)) GITHUB_API_RATE_LIMIT_FALLBACK_MS else 5L * 60L * 1000L
    val cooldownUntil = listOfNotNull(retryAfterUntil, rateLimitResetUntil).filter { it > now }.minOrNull() ?: fallbackUntil
    if (cooldownUntil > githubApiCooldownUntilMs) {
        githubApiCooldownUntilMs = cooldownUntil
        Log.w(
            UPDATE_LOG_TAG,
            "[WARN] Update check: GitHub API cooldown ${(cooldownUntil - now) / 1000}s after HTTP $responseCode"
        )
    }
}
