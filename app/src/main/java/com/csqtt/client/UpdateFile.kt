package com.csqtt.client

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** The APK of a release for this phone, as GitHub's feed gives it. */
data class UpdateFile(val name: String, val url: String, val size: Long, val sha256: String)

/** Null for one that could not be checked once it is here: such a release is left to its page. */
internal fun updateFile(name: String, url: String, size: Long, sha256: String): UpdateFile? =
    UpdateFile(name, url, size, sha256.lowercase()).takeIf { size > 0 && url.startsWith(HTTPS) && SHA256.matches(it.sha256) }

/**
 * Of a release's [assets] the APK for the first of [abis] (the phone's own, best first), else the one for all. The installed
 * one may be either: they carry the same key and the same version numbers.
 */
internal fun updateFileFor(assets: List<FeedAsset>, applicationId: String, abis: List<String>): UpdateFile? {
    val ours = assets.filter { it.name.startsWith("$applicationId-") }
    val asset = (abis + "universal").firstNotNullOfOrNull { abi -> ours.firstOrNull { it.name.endsWith("-$abi.apk") } } ?: return null
    return updateFile(asset.name, asset.url, asset.size, asset.digest.removePrefix("sha256:"))
}

private val SHA256 = Regex("[0-9a-f]{64}")
private const val HTTPS = "https://"

/** Why an update did not come to its end; each has its words in the dialog. */
internal enum class UpdateFail {
    /** GitHub did not answer, or stopped halfway. */
    Network,
    /** Not the file the release names, or not one of ours: deleted. */
    Damaged,
    /** The new version asks for a newer Android. */
    OldAndroid,
    NoRoom,
    /** The phone does not let csqtt install. */
    Blocked,
    /** Google's check of who made the app. */
    Google,
    /** The hotspot stayed on: its guests would go past the VPN. */
    Hotspot,
    /** Android's general «no». */
    Refused,
}

internal class UpdateFailed(val why: UpdateFail, message: String) : Exception(message)

/**
 * An update's APK on its way to the phone, in [dir]. It is named by its sum, so what lies there is this file or a beginning of it, and
 * a download that broke off goes on where it stopped.
 */
internal class UpdateDownload(
    private val dir: File,
    private val file: UpdateFile,
    /** Tests wait for nothing. */
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val connect: (URL, HttpURLConnection.() -> Unit) -> HttpURLConnection = { url, setup -> TunnelDial.connect(url, TunnelDial.UPDATE, setup = setup) },
) {
    val apk = File(dir, "csqtt-${file.sha256.take(16)}.apk")
    val whole: Boolean get() = apk.length() == file.size

    @Volatile private var open: HttpURLConnection? = null

    /** Ends a read that waits for the server; the coroutine is cancelled by its owner. */
    fun stop() { runCatching { open?.disconnect() } }

    /** Brings the whole file and checks it against its sum. [progress]: the bytes here, and whether they come through the VPN. */
    suspend fun run(progress: (done: Long, vpn: Boolean) -> Unit) {
        dir.mkdirs()
        dir.listFiles { other -> other != apk }?.forEach(File::delete)
        if (apk.length() > file.size) apk.delete()
        var failures = 0
        while (!whole) {
            val before = apk.length()
            try {
                part(progress)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (generateSequence<Throwable>(error) { it.cause }.take(8).any { it is ErrnoException && it.errno == OsConstants.ENOSPC }) {
                    throw UpdateFailed(UpdateFail.NoRoom, "нет места")
                }
                failures = if (apk.length() > before) 1 else failures + 1
                if (failures >= TRIES) throw UpdateFailed(UpdateFail.Network, error.message ?: error.javaClass.simpleName)
                pause(1_000L shl (failures - 1))
            }
        }
        if (sha256(apk) != file.sha256) {
            apk.delete()
            throw UpdateFailed(UpdateFail.Damaged, "сумма файла не та")
        }
    }

    private suspend fun part(progress: (Long, Boolean) -> Unit) {
        val from = apk.length()
        // always from GitHub's own address: the one behind it is good for minutes
        var url = URL(file.url)
        repeat(REDIRECTS) {
            val connection = connect(url) {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 10_000
                readTimeout = READ_MS
                setRequestProperty("User-Agent", UPDATE_AGENT)
                setRequestProperty("Accept-Encoding", "identity")
                if (from > 0) setRequestProperty("Range", "bytes=$from-")
            }
            open = connection
            try {
                currentCoroutineContext().ensureActive()
                val code = connection.responseCode
                if (code in 300..399) {
                    url = URL(url, connection.getHeaderField("Location") ?: throw IOException("HTTP $code"))
                    if (!url.toString().startsWith(HTTPS)) throw IOException("не HTTPS")
                    return@repeat
                }
                val goesOn = code == HttpURLConnection.HTTP_PARTIAL && connection.getHeaderField("Content-Range")?.startsWith("bytes $from-") == true
                if (!goesOn && code != HttpURLConnection.HTTP_OK) {
                    // it does not know the place we are at: from the start the next time
                    if (code == HTTP_RANGE || code == HttpURLConnection.HTTP_PARTIAL) apk.delete()
                    throw IOException("HTTP $code")
                }
                take(connection, if (goesOn) from else 0, progress)
                return
            } finally {
                open = null
                connection.disconnect()
            }
        }
        throw IOException("слишком много переадресаций")
    }

    private suspend fun take(connection: HttpURLConnection, from: Long, progress: (Long, Boolean) -> Unit) {
        val vpn = connection.usingProxy()
        var done = from
        FileOutputStream(apk, from > 0).use { out ->
            connection.inputStream.use { body ->
                val buffer = ByteArray(64 * 1024)
                progress(done, vpn)
                while (done < file.size) {
                    val read = body.read(buffer, 0, minOf(buffer.size.toLong(), file.size - done).toInt())
                    currentCoroutineContext().ensureActive()
                    if (read < 0) throw IOException("оборвалось на $done из ${file.size}")
                    out.write(buffer, 0, read)
                    done += read
                    progress(done, vpn)
                }
            }
        }
    }

    companion object {
        /** In a row, none of which brought a byte. */
        const val TRIES = 5
        private const val REDIRECTS = 5
        private const val READ_MS = 20_000
        private const val HTTP_RANGE = 416
    }
}

internal fun sha256(file: File): String {
    val sum = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            sum.update(buffer, 0, read)
        }
    }
    return sum.digest().toHex()
}

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

/** What Android reads of an APK. [signers]: of the installed app its key; of a file every key its signature vouches for. */
internal data class ApkFacts(val id: String, val versionCode: Long, val minSdk: Int, val signers: Set<String>)

/** What is wrong with the file before Android is asked, null for nothing. Android checks its signature once more itself. */
internal fun apkFault(ours: ApkFacts, apk: ApkFacts?, sdk: Int): UpdateFail? = when {
    // the file is the release's own, its sum was right: Android reads none that asks for a newer one
    apk == null -> UpdateFail.OldAndroid
    apk.id != ours.id || ours.signers.isEmpty() || !apk.signers.containsAll(ours.signers) -> UpdateFail.Damaged
    apk.versionCode <= ours.versionCode -> UpdateFail.Damaged
    apk.minSdk > sdk -> UpdateFail.OldAndroid
    else -> null
}

internal fun installedFacts(context: Context): ApkFacts =
    facts(context.packageManager.getPackageInfo(context.packageName, SIGNATURES), installed = true)

internal fun apkFacts(context: Context, apk: File): ApkFacts? =
    context.packageManager.getPackageArchiveInfo(apk.path, SIGNATURES)?.let { facts(it, installed = false) }

// both: Android 9 and 10 read a file's signature only when asked the old way
@Suppress("DEPRECATION")
@SuppressLint("PackageManagerGetSignatures")
private val SIGNATURES = PackageManager.GET_SIGNATURES or
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0

@Suppress("DEPRECATION")
private fun facts(info: PackageInfo, installed: Boolean): ApkFacts {
    val signing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.signingInfo else null
    val keys = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.P || signing == null -> info.signatures
        installed || signing.hasMultipleSigners() -> signing.apkContentsSigners
        else -> signing.signingCertificateHistory
    }.orEmpty()
    return ApkFacts(
        id = info.packageName,
        versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong(),
        minSdk = info.applicationInfo?.minSdkVersion ?: 0,
        signers = keys.mapTo(HashSet()) { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHex() },
    )
}
