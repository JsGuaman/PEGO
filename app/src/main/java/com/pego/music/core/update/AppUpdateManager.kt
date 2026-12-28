package com.pego.music.core.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.pego.music.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class AppUpdateInfo(
    val latestVersion: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?
)

/**
 * Lightweight GitHub Releases update checker & in-app APK installer for FOSS distribution
 * (GitHub Releases / Obtainium / IzzyOnDroid).
 */
class AppUpdateManager(
    private val context: Context,
    private val httpClient: OkHttpClient
) {
    private val prefs = context.applicationContext
        .getSharedPreferences("pego_update_prefs", Context.MODE_PRIVATE)

    suspend fun checkForUpdate(force: Boolean = false): AppUpdateInfo? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force) {
            val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0L)
            if (now - lastCheck < CHECK_INTERVAL_MS) return@withContext null
        }

        val req = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PEGO/${BuildConfig.VERSION_NAME}")
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

                val root = JSONObject(resp.body?.string().orEmpty())
                val tag = root.optString("tag_name", "").trim()
                val htmlUrl = root.optString("html_url", RELEASES_PAGE_URL)
                val body = root.optString("body", "").trim()
                if (tag.isBlank() || !isNewerVersion(tag, BuildConfig.VERSION_NAME)) {
                    return@use null
                }

                val dismissedTag = prefs.getString(KEY_DISMISSED_TAG, "")
                if (!force && dismissedTag == tag) {
                    return@use null
                }

                val assets = root.optJSONArray("assets")
                var apkUrl: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                            break
                        }
                    }
                }

                AppUpdateInfo(
                    latestVersion = tag,
                    releaseNotes = body.take(900),
                    htmlUrl = htmlUrl,
                    apkDownloadUrl = apkUrl
                )
            }
        }.getOrNull()
    }

    fun dismissTag(tag: String) {
        prefs.edit().putString(KEY_DISMISSED_TAG, tag).apply()
    }

    suspend fun downloadUpdateApk(
        url: String,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(updatesDir, "PEGO-update.apk")
        if (outFile.exists()) outFile.delete()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "PEGO/${BuildConfig.VERSION_NAME}")
            .get()
            .build()

        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val total = body.contentLength().coerceAtLeast(1L)
                var copied = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            copied += read
                            val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                withContext(Dispatchers.Main) { onProgress(pct) }
                            }
                        }
                    }
                }
                if (outFile.exists() && outFile.length() > 100_000L) outFile else null
            }
        }.getOrNull()
    }

    fun launchApkInstaller(activityContext: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activityContext.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activityContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { activityContext.startActivity(settingsIntent) }
            return false
        }

        val uri = FileProvider.getUriForFile(
            activityContext,
            "${activityContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            activityContext.startActivity(installIntent)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/JsGuaman/PEGO/releases/latest"
        private const val RELEASES_PAGE_URL = "https://github.com/JsGuaman/PEGO/releases/latest"
        private const val KEY_LAST_CHECK = "last_update_check_ms"
        private const val KEY_DISMISSED_TAG = "dismissed_release_tag"
        private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L

        fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
            val remoteNums = parseSemverParts(remoteTag)
            val currentNums = parseSemverParts(currentVersion)
            val maxLen = maxOf(remoteNums.size, currentNums.size)
            for (i in 0 until maxLen) {
                val r = remoteNums.getOrElse(i) { 0 }
                val c = currentNums.getOrElse(i) { 0 }
                if (r != c) return r > c
            }
            return false
        }

        private fun parseSemverParts(raw: String): List<Int> {
            val cleaned = raw.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-')
            return cleaned.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        }
    }
}
