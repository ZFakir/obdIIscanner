package com.swift.obd

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseUpdateInfo(
    val tagName: String,
    val versionClean: String,
    val releaseNotes: String,
    val apkName: String,
    val downloadUrl: String,
    val apkSizeBytes: Long
)

enum class UpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    ERROR
}

data class AppUpdateState(
    val currentVersion: String,
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val available: ReleaseUpdateInfo? = null,
    val downloadProgress: Float = 0f,
    val downloadedApk: File? = null,
    val message: String = ""
)

/**
 * Checks GitHub Releases (ZFakir/obdIIscanner) for newer APKs, downloads with live progress,
 * and launches the Android package installer via FileProvider.
 */
class AppUpdateManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val REPO = "ZFakir/obdIIscanner"
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO/releases/latest"
        private const val ALL_RELEASES_API = "https://api.github.com/repos/$REPO/releases?per_page=5"
        private const val PREFS_NAME = "swift_obd_prefs"
        private const val KEY_LAST_CHECK_MS = "update_last_check_ms"
        private const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }

    val currentVersionName: String = try {
        val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        pInfo.versionName ?: "1.0.0"
    } catch (_: Exception) {
        "1.0.0"
    }

    private val _state = MutableStateFlow(AppUpdateState(currentVersion = currentVersionName))
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    fun checkIfDue() {
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        if (System.currentTimeMillis() - last >= AUTO_CHECK_INTERVAL_MS) {
            checkForUpdates(silent = true)
        }
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (_state.value.phase == UpdatePhase.CHECKING || _state.value.phase == UpdatePhase.DOWNLOADING) {
            return
        }
        scope.launch(Dispatchers.IO) {
            if (!silent) {
                _state.value = _state.value.copy(
                    phase = UpdatePhase.CHECKING,
                    message = "Checking GitHub ($REPO)..."
                )
            }
            try {
                val release = fetchLatestReleaseWithApk()
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()

                if (release == null) {
                    if (!silent) {
                        _state.value = _state.value.copy(
                            phase = UpdatePhase.UP_TO_DATE,
                            available = null,
                            message = "No APK releases found on GitHub"
                        )
                    }
                    return@launch
                }

                if (isNewerVersion(release.versionClean, currentVersionName)) {
                    _state.value = _state.value.copy(
                        phase = UpdatePhase.UPDATE_AVAILABLE,
                        available = release,
                        downloadProgress = 0f,
                        message = "Update ${release.tagName} available"
                    )
                } else {
                    _state.value = _state.value.copy(
                        phase = if (silent) UpdatePhase.IDLE else UpdatePhase.UP_TO_DATE,
                        available = null,
                        message = "Up to date (v$currentVersionName)"
                    )
                }
            } catch (e: Exception) {
                if (!silent) {
                    _state.value = _state.value.copy(
                        phase = UpdatePhase.ERROR,
                        message = "Check failed: ${e.message ?: "network error"}"
                    )
                }
            }
        }
    }

    fun downloadAndInstall(onNeedInstallPermission: () -> Unit) {
        val release = _state.value.available ?: return
        if (_state.value.phase == UpdatePhase.DOWNLOADING) return

        // If already downloaded this exact tag, install immediately
        val cached = _state.value.downloadedApk
        if (cached != null && cached.exists() && cached.name.contains(release.versionClean)) {
            triggerInstall(cached, onNeedInstallPermission)
            return
        }

        scope.launch(Dispatchers.IO) {
            _state.value = _state.value.copy(
                phase = UpdatePhase.DOWNLOADING,
                downloadProgress = 0f,
                message = "Downloading ${release.apkName}..."
            )
            var conn: HttpURLConnection? = null
            try {
                // Clean old cached APKs
                updatesDir.listFiles()?.forEach { it.delete() }
                val dest = File(updatesDir, "swift-obd-${release.versionClean}.apk")

                conn = openFollowingRedirects(release.downloadUrl)
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.apkSizeBytes
                var downloaded = 0L

                BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                    FileOutputStream(dest).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var lastReportMs = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            out.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 100L) {
                                val prog = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                _state.value = _state.value.copy(
                                    downloadProgress = prog,
                                    message = "Downloading ${(prog * 100).toInt()}% (${"%.1f".format(downloaded / 1_048_576.0)} MB)"
                                )
                                lastReportMs = now
                            }
                        }
                        out.flush()
                    }
                }

                if (!dest.exists() || dest.length() < 100_000L) {
                    throw IllegalStateException("Downloaded APK is incomplete")
                }

                _state.value = _state.value.copy(
                    phase = UpdatePhase.READY_TO_INSTALL,
                    downloadProgress = 1f,
                    downloadedApk = dest,
                    message = "Ready to install ${release.tagName}"
                )

                withContext(Dispatchers.Main) {
                    triggerInstall(dest, onNeedInstallPermission)
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    phase = UpdatePhase.ERROR,
                    message = "Download failed: ${e.message ?: "error"}"
                )
            } finally {
                conn?.disconnect()
            }
        }
    }

    fun retryInstallIfDownloaded(onNeedInstallPermission: () -> Unit) {
        val apk = _state.value.downloadedApk ?: return
        if (apk.exists()) {
            triggerInstall(apk, onNeedInstallPermission)
        }
    }

    private fun triggerInstall(apkFile: File, onNeedInstallPermission: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            onNeedInstallPermission()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return
        }

        val apkUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    private fun fetchLatestReleaseWithApk(): ReleaseUpdateInfo? {
        // 1. Try /releases/latest
        fetchJson(LATEST_RELEASE_API)?.let { raw ->
            parseReleaseObject(JSONObject(raw))?.let { return it }
        }
        // 2. Fallback to /releases list (in case latest is pre-release)
        val listRaw = fetchJson(ALL_RELEASES_API) ?: return null
        val arr = JSONArray(listRaw)
        for (i in 0 until arr.length()) {
            val rel = parseReleaseObject(arr.getJSONObject(i))
            if (rel != null) return rel
        }
        return null
    }

    private fun parseReleaseObject(obj: JSONObject): ReleaseUpdateInfo? {
        val tag = obj.optString("tag_name", "").trim()
        if (tag.isEmpty()) return null
        val assets = obj.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name", "")
            val url = a.optString("browser_download_url", "")
            if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                return ReleaseUpdateInfo(
                    tagName = tag,
                    versionClean = cleanVersion(tag),
                    releaseNotes = obj.optString("body", "").trim().ifEmpty { "Latest build from $REPO" },
                    apkName = name,
                    downloadUrl = url,
                    apkSizeBytes = a.optLong("size", 0L)
                )
            }
        }
        return null
    }

    private fun fetchJson(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "SwiftOBD/$currentVersionName (Android)")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn?.disconnect()
        }
    }

    private fun openFollowingRedirects(startUrl: String): HttpURLConnection {
        var current = startUrl
        repeat(5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "SwiftOBD/$currentVersionName (Android)")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect missing Location")
                current = loc
            } else if (code == HttpURLConnection.HTTP_OK) {
                return conn
            } else {
                conn.disconnect()
                throw IllegalStateException("HTTP $code")
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun cleanVersion(raw: String): String {
        val m = Regex("(\\d+(?:\\.\\d+)*)").find(raw)
        return m?.groupValues?.get(1) ?: "0.0.0"
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = cleanVersion(remote).split('.').map { it.toIntOrNull() ?: 0 }
        val lParts = cleanVersion(local).split('.').map { it.toIntOrNull() ?: 0 }
        val len = maxOf(rParts.size, lParts.size)
        for (i in 0 until len) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
