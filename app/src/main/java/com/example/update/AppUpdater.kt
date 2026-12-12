package com.example.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class AppReleaseInfo(
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val assetFileName: String,
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val release: AppReleaseInfo) : UpdateCheckResult

    data class UpToDate(val currentVersion: String) : UpdateCheckResult

    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Lightweight self-updater backed solely by [HttpURLConnection], [org.json], and [FileProvider]
 * for installing signed APK releases from GitHub Releases (with automatic fallback from
 * `/releases/latest` to `/releases` when pre-releases exist or latest returns HTTP 404).
 */
object AppUpdater {

    private const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/Allen-Walker666/VisionClick/releases/latest"
    private const val ALL_RELEASES_API_URL =
        "https://api.github.com/repos/Allen-Walker666/VisionClick/releases"
    const val RELEASES_NOT_FOUND_MESSAGE =
        "Релизы не найдены (проверьте, что репозиторий Public и создан Release)"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECT_HOPS = 5
    private const val UPDATES_DIR_NAME = "updates"
    private const val UPDATE_APK_NAME = "update.apk"

    suspend fun checkForUpdates(
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            try {
                val (latestCode, latestBody, latestReason) = fetchApiJson(LATEST_RELEASE_API_URL)
                val release: AppReleaseInfo? =
                    when {
                        latestCode in 200..299 && latestBody != null -> parseReleaseJson(latestBody)
                        latestCode == HttpURLConnection.HTTP_NOT_FOUND -> {
                            val (allCode, allBody, allReason) = fetchApiJson(ALL_RELEASES_API_URL)
                            when {
                                allCode in 200..299 && allBody != null -> {
                                    val parsed = parseReleasesArrayJson(allBody)
                                    if (parsed == null) {
                                        return@withContext UpdateCheckResult.Error(RELEASES_NOT_FOUND_MESSAGE)
                                    }
                                    parsed
                                }
                                allCode == HttpURLConnection.HTTP_NOT_FOUND ||
                                    allCode == HttpURLConnection.HTTP_FORBIDDEN -> {
                                    return@withContext UpdateCheckResult.Error(RELEASES_NOT_FOUND_MESSAGE)
                                }
                                else -> {
                                    return@withContext UpdateCheckResult.Error(
                                        "HTTP $allCode ($allReason)"
                                    )
                                }
                            }
                        }
                        latestCode == HttpURLConnection.HTTP_FORBIDDEN -> {
                            return@withContext UpdateCheckResult.Error(RELEASES_NOT_FOUND_MESSAGE)
                        }
                        else -> {
                            return@withContext UpdateCheckResult.Error(
                                "HTTP $latestCode ($latestReason)"
                            )
                        }
                    }

                if (release == null) {
                    return@withContext UpdateCheckResult.Error(RELEASES_NOT_FOUND_MESSAGE)
                }

                if (isNewerVersion(remoteVersion = release.versionName, currentVersion = currentVersion)) {
                    UpdateCheckResult.UpdateAvailable(release)
                } else {
                    UpdateCheckResult.UpToDate(currentVersion)
                }
            } catch (ex: Exception) {
                UpdateCheckResult.Error(ex.localizedMessage ?: "Нет соединения с сервером")
            }
        }

    private fun fetchApiJson(apiUrl: String): Triple<Int, String?, String> {
        val connection = openConnection(apiUrl)
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        return try {
            val code = connection.responseCode
            val reason = connection.responseMessage?.takeIf { it.isNotBlank() } ?: "HTTP $code"
            val body =
                if (code in 200..299) {
                    connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            Triple(code, body, reason)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Downloads the APK from [downloadUrl] into `cacheDir/updates/update.apk`, reporting
     * progress percentages in [0..100] (or `-1` if Content-Length is unavailable).
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit,
    ): File =
        withContext(Dispatchers.IO) {
            val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME).apply { mkdirs() }
            val targetFile = File(updatesDir, UPDATE_APK_NAME)
            val tempFile = File(updatesDir, "$UPDATE_APK_NAME.part")
            if (tempFile.exists()) tempFile.delete()

            val connection = openConnectionFollowingRedirects(downloadUrl)
            try {
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw IOException("HTTP $responseCode")
                }

                val totalBytes = connection.contentLengthLong
                var downloadedBytes = 0L
                var lastReportedPercent = -1

                connection.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(8 * 1024)
                        while (true) {
                            ensureActive()
                            val bytesRead = input.read(buffer)
                            if (bytesRead == -1) break
                            output.write(buffer, 0, bytesRead)
                            downloadedBytes += bytesRead

                            if (totalBytes > 0L) {
                                val percent =
                                    ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (percent != lastReportedPercent) {
                                    lastReportedPercent = percent
                                    onProgress(percent)
                                }
                            } else if (lastReportedPercent != -1) {
                                lastReportedPercent = -1
                                onProgress(-1)
                            }
                        }
                        output.flush()
                    }
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                onProgress(100)
                targetFile
            } catch (ex: Exception) {
                if (tempFile.exists()) tempFile.delete()
                throw ex
            } finally {
                connection.disconnect()
            }
        }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun createInstallApkIntent(context: Context, apkFile: File): Intent {
        val authority = "${context.packageName}.fileprovider"
        val apkUri = FileProvider.getUriForFile(context, authority, apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun parseReleaseJson(rawJson: String): AppReleaseInfo? {
        return parseReleaseObject(JSONObject(rawJson))
    }

    /**
     * Parses GitHub `/releases` JSON array (including pre-releases) and returns the first release
     * entry containing a downloadable asset.
     */
    fun parseReleasesArrayJson(rawJson: String): AppReleaseInfo? {
        val array = JSONArray(rawJson)
        if (array.length() == 0) return null
        val firstRelease = array.optJSONObject(0) ?: return null
        return parseReleaseObject(firstRelease)
    }

    private fun parseReleaseObject(json: JSONObject): AppReleaseInfo? {
        val rawTag = json.optString("tag_name").trim()
        if (rawTag.isEmpty()) return null

        val normalizedVersion = normalizeVersion(rawTag)
        if (normalizedVersion.isEmpty()) return null

        val releaseNotes = json.optString("body").trim()
        val assets = json.optJSONArray("assets") ?: return null
        if (assets.length() == 0) return null

        var chosenUrl: String? = null
        var chosenName = "VisionClick-$rawTag.apk"

        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name").trim()
            val url = asset.optString("browser_download_url").trim()
            if (url.isNotEmpty() && name.endsWith(".apk", ignoreCase = true)) {
                chosenUrl = url
                chosenName = name
                break
            }
        }

        if (chosenUrl == null) {
            val firstAsset = assets.optJSONObject(0)
            chosenUrl =
                firstAsset?.optString("browser_download_url")?.trim()?.takeIf { it.isNotEmpty() }
            chosenName =
                firstAsset?.optString("name")?.trim()?.takeIf { it.isNotEmpty() } ?: chosenName
        }

        val downloadUrl = chosenUrl ?: return null
        return AppReleaseInfo(
            versionName = normalizedVersion,
            tagName = rawTag,
            releaseNotes = releaseNotes,
            downloadUrl = downloadUrl,
            assetFileName = chosenName,
        )
    }

    fun normalizeVersion(version: String): String {
        return version.trim().removePrefix("v").removePrefix("V").substringBefore('-').trim()
    }

    /**
     * Numerically compares dotted semantic versions (e.g. "1.10.0" > "1.2.0" > "1.1.0").
     */
    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remoteParts = normalizeVersion(remoteVersion).split('.').map { it.toIntOrNull() ?: 0 }
        val currentParts = normalizeVersion(currentVersion).split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val remoteNum = remoteParts.getOrElse(i) { 0 }
            val currentNum = currentParts.getOrElse(i) { 0 }
            if (remoteNum != currentNum) {
                return remoteNum > currentNum
            }
        }
        return false
    }

    private fun openConnection(urlString: String): HttpURLConnection {
        val url = URL(urlString)
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "VisionClick-Android/${BuildConfig.VERSION_NAME}")
        }
    }

    private fun openConnectionFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            val conn = openConnection(currentUrl)
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while downloading update")
    }
}
