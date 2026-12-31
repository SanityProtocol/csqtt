package com.csqtt.client

import android.content.pm.PackageInstaller
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection

/** The update's file: which one, how it comes, and what is checked before Android is asked. */
class UpdateFileTest {
    private val app = "net.sanityprotocol.csqtt"
    private val sum = "ab".repeat(32)

    @get:Rule
    val folder = TemporaryFolder()

    private var server: HttpServer? = null

    @After
    fun down() { server?.stop(0) }

    private fun asset(abi: String, digest: String = "sha256:$sum", url: String = "https://github.com/$abi") =
        FeedAsset("$app-2.7.0-$abi.apk", url, 36_000_000, digest)

    @Test
    fun `the phone's own file, else the one for all`() {
        val assets = listOf(FeedAsset("csqtt-linux-x86_64", "https://github.com/x", 5, "sha256:$sum"), asset("universal"), asset("armeabi-v7a"), asset("arm64-v8a"))
        fun chosen(vararg abis: String) = updateFileFor(assets, app, abis.toList())?.url
        assertEquals("https://github.com/arm64-v8a", chosen("arm64-v8a", "armeabi-v7a", "armeabi"))
        assertEquals("https://github.com/armeabi-v7a", chosen("armeabi-v7a", "armeabi"))
        assertEquals("https://github.com/universal", chosen("riscv64"))
        assertNull("another app's", updateFileFor(assets, "$app.forktest", listOf("arm64-v8a")))
        assertNull("nothing for it", updateFileFor(listOf(asset("arm64-v8a")), app, listOf("x86_64")))
    }

    @Test
    fun `a file that could not be checked is none`() {
        assertEquals(sum, updateFileFor(listOf(asset("universal", "sha256:${sum.uppercase()}")), app, emptyList())?.sha256)
        for (digest in listOf("", "sha512:$sum", "sha256:abc")) assertNull(digest, updateFileFor(listOf(asset("universal", digest)), app, emptyList()))
        assertNull("HTTPS alone", updateFile("a.apk", "http://x/a.apk", 5, sum))
        assertNull(updateFile("a.apk", "https://x/a.apk", 0, sum))
    }

    @Test
    fun `the feed gives the file's size and sum`() {
        val json = """[{"tag_name": "v2.7.0", "html_url": "https://x", "assets": [{"name": "$app-2.7.0-universal.apk", "size": 46189352,
            "digest": "sha256:$sum", "browser_download_url": "https://github.com/u.apk"}, {"name": "$app-2.7.0-x86.apk", "digest": null}]}]"""
        assertEquals(UpdateFile("$app-2.7.0-universal.apk", "https://github.com/u.apk", 46_189_352, sum), parseReleaseFeed(json)!![0].offered(app, listOf("arm64-v8a")).file)
    }

    // ---- the download, from a server that stands in for GitHub and for the address behind it ----

    private val bytes = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val ranges = CopyOnWriteArrayList<String>()

    private fun sumOf(of: ByteArray) = MessageDigest.getInstance("SHA-256").digest(of).joinToString("") { "%02x".format(it) }

    /** [part]: what one request brings of the file, from its place on; null: the server hangs up with nothing. */
    private fun serve(range: Boolean = true, part: (from: Int, request: Int) -> ByteArray?): UpdateFile {
        val http = SubscriptionTestServers.https()
        val at = "https://127.0.0.1:${http.address.port}"
        http.createContext("/release") { it.responseHeaders.add("Location", "$at/file"); it.sendResponseHeaders(302, -1); it.close() }
        http.createContext("/file") { exchange: HttpExchange ->
            val asked = exchange.requestHeaders.getFirst("Range").orEmpty()
            ranges += asked
            val from = if (range && asked.isNotEmpty()) asked.removePrefix("bytes=").removeSuffix("-").toInt() else 0
            val body = part(from, ranges.size)
            if (body != null) {
                if (from > 0) exchange.responseHeaders.add("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                exchange.sendResponseHeaders(if (from > 0) 206 else 200, (bytes.size - from).toLong())
                runCatching { exchange.responseBody.write(body); exchange.responseBody.flush() }
            }
            exchange.close()
        }
        http.start()
        server = http
        return UpdateFile("a.apk", "$at/release", bytes.size.toLong(), sumOf(bytes))
    }

    private var tries = 0

    /** The platform's own rule for the server's certificate, with the fixture's authority. */
    private val connect = { url: URL, setup: HttpURLConnection.() -> Unit ->
        if (url.path == "/release") tries++
        (url.openConnection() as HttpURLConnection).apply { (this as? HttpsURLConnection)?.sslSocketFactory = SubscriptionTestServers.trusting; setup(); connect() }
    }

    private fun bring(file: UpdateFile, seen: (Long) -> Unit = {}): UpdateDownload {
        val download = UpdateDownload(folder.root, file, pause = {}, connect = connect)
        runBlocking { download.run { done, _ -> seen(done) } }
        return download
    }

    @Test
    fun `it comes whole, through the redirect, and the files of other versions go`() {
        val old = folder.newFile("csqtt-old.apk")
        val seen = ArrayList<Long>()
        val got = bring(serve { from, _ -> bytes.copyOfRange(from, bytes.size) }, seen::add)
        assertArrayEquals(bytes, got.apk.readBytes())
        assertTrue(got.whole && !old.exists() && seen.last() == bytes.size.toLong())
        // there already: checked again, not asked for
        bring(UpdateFile("a.apk", "https://127.0.0.1:1/none", bytes.size.toLong(), sumOf(bytes)))
        assertEquals(1, ranges.size)
    }

    @Test
    fun `broken off, it goes on where it stopped`() {
        val got = bring(serve { from, _ -> bytes.copyOfRange(from, minOf(from + 100_000, bytes.size)) })
        assertArrayEquals(bytes, got.apk.readBytes())
        assertEquals("", ranges.first())
        assertTrue("$ranges", ranges.drop(1).isNotEmpty() && ranges.drop(1).all { it.startsWith("bytes=") && it != "bytes=0-" })
    }

    @Test
    fun `a server that knows no parts sends it from the start`() {
        val got = bring(serve(range = false) { _, request -> if (request == 1) bytes.copyOf(100_000) else bytes })
        assertArrayEquals(bytes, got.apk.readBytes())
    }

    @Test
    fun `five tries with nothing new are the end, and what came stays`() {
        val file = serve { from, request -> if (request == 1) bytes.copyOf(100_000) else null.also { check(from > 0) } }
        val failed = runCatching { bring(file) }.exceptionOrNull() as UpdateFailed
        assertEquals(UpdateFail.Network, failed.why)
        // (the first try brought something, so it counts as the first of five)
        assertEquals(UpdateDownload.TRIES, tries)
        assertTrue(UpdateDownload(folder.root, file).apk.length() in 1 until bytes.size)
    }

    @Test
    fun `a redirect off HTTPS is not followed`() {
        val file = serve { from, _ -> bytes.copyOfRange(from, bytes.size) }
        val away = file.copy(url = file.url.removeSuffix("release") + "away")
        server!!.createContext("/away") { it.responseHeaders.add("Location", "http://127.0.0.1:1/file"); it.sendResponseHeaders(302, -1); it.close() }
        assertEquals(UpdateFail.Network, (runCatching { bring(away) }.exceptionOrNull() as UpdateFailed).why)
        assertTrue(ranges.isEmpty())
    }

    @Test
    fun `another file than the one named is deleted`() {
        val file = serve { from, _ -> bytes.copyOfRange(from, bytes.size) }.copy(sha256 = sum)
        assertEquals(UpdateFail.Damaged, (runCatching { bring(file) }.exceptionOrNull() as UpdateFailed).why)
        assertFalse(UpdateDownload(folder.root, file).apk.exists())
    }

    @Test
    fun `left, it stops and keeps what came`() = runBlocking {
        val file = serve { from, _ -> bytes.copyOfRange(from, bytes.size) }
        val download = UpdateDownload(folder.root, file, pause = {}, connect = connect)
        lateinit var job: kotlinx.coroutines.Deferred<Unit>
        job = async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) { download.run { done, _ -> if (done > 0) job.cancel() } }
        assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
        job.join()
        assertTrue(download.apk.length() in 1 until bytes.size)
    }

    // ---- before Android is asked ----

    @Test
    fun `only a newer version of ours with our key goes to Android`() {
        val ours = ApkFacts(app, 240, 26, setOf("key"))
        val next = ApkFacts(app, 250, 26, setOf("key"))
        assertNull(apkFault(ours, next, 26))
        assertNull("a key that replaced ours, vouched for by it", apkFault(ours, next.copy(signers = setOf("key", "new")), 26))
        assertEquals("Android reads no APK that asks for a newer one", UpdateFail.OldAndroid, apkFault(ours, null, 26))
        assertEquals(UpdateFail.Damaged, apkFault(ours, next.copy(id = "$app.other"), 26))
        assertEquals(UpdateFail.Damaged, apkFault(ours, next.copy(signers = setOf("foreign")), 26))
        assertEquals(UpdateFail.Damaged, apkFault(ours, next.copy(signers = emptySet()), 26))
        assertEquals("a key of ours that did not read", UpdateFail.Damaged, apkFault(ours.copy(signers = emptySet()), next, 26))
        assertEquals(UpdateFail.Damaged, apkFault(ours, next.copy(versionCode = 240), 26))
        assertEquals(UpdateFail.OldAndroid, apkFault(ours, next.copy(minSdk = 29), 28))
    }

    @Test
    fun `Android's no in the user's terms`() {
        assertNull(installFault(PackageInstaller.STATUS_SUCCESS, null))
        assertEquals(UpdateFail.Blocked, installFault(PackageInstaller.STATUS_FAILURE_BLOCKED, null))
        assertEquals(UpdateFail.NoRoom, installFault(PackageInstaller.STATUS_FAILURE_STORAGE, null))
        assertEquals(UpdateFail.Refused, installFault(PackageInstaller.STATUS_FAILURE, null))
        assertEquals(UpdateFail.Google, installFault(PackageInstaller.STATUS_FAILURE_ABORTED, 2))
        assertEquals("no network for Google's check", UpdateFail.Refused, installFault(PackageInstaller.STATUS_FAILURE, 1))
        val old = "INSTALL_FAILED_OLDER_SDK: Requires newer sdk version"
        assertEquals(UpdateFail.OldAndroid, installFault(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, null, old))
        assertEquals(UpdateFail.Refused, installFault(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, null, "INSTALL_FAILED_USER_RESTRICTED"))
    }

    @Test
    fun `the user's own no is told from the phone's protection`() {
        assertTrue(saidNo(PackageInstaller.STATUS_FAILURE_ABORTED, "INSTALL_FAILED_ABORTED: User rejected permissions"))
        assertTrue(saidNo(PackageInstaller.STATUS_FAILURE_ABORTED, null))
        val stopped = "INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed"
        assertFalse(saidNo(PackageInstaller.STATUS_FAILURE_ABORTED, stopped))
        assertEquals(UpdateFail.Blocked, installFault(PackageInstaller.STATUS_FAILURE_ABORTED, null, stopped))
    }
}
