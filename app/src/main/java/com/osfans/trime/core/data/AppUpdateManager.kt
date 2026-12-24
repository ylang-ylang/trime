/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.osfans.trime.BuildConfig
import com.osfans.trime.R
import com.osfans.trime.TrimeApplication
import com.osfans.trime.util.appContext
import com.osfans.trime.util.createNotificationChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.systemservices.notificationManager
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

object AppUpdateManager {
    private const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/ylang-ylang/trime/releases/latest"
    private const val UPDATES_DIR_NAME = "updates"
    private const val APK_FILE_NAME = "trime-update.apk"
    private const val TEMP_FILE_NAME = "$APK_FILE_NAME.tmp"

    private const val CHANNEL_ID = "app-update"
    private const val NOTIFY_ID = 2342
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000
    private const val MAX_REDIRECTS = 5
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 400L

    sealed interface State {
        data object Idle : State

        data object Checking : State

        data class UpToDate(
            val currentVersionName: String,
            val latestVersionName: String,
        ) : State

        data class Available(
            val manifest: UpdateManifest,
        ) : State

        data class Downloading(
            val manifest: UpdateManifest,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : State {
            val progressPercent: Int
                get() =
                    if (totalBytes > 0L) {
                        ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
        }

        data class ReadyToInstall(
            val manifest: UpdateManifest,
            val apkFile: File,
        ) : State

        data class Failed(
            val reason: String,
        ) : State
    }

    private val updatesDir: File
        get() = File(appContext.cacheDir, UPDATES_DIR_NAME)

    private val apkFile: File
        get() = File(updatesDir, APK_FILE_NAME)

    private val tempFile: File
        get() = File(updatesDir, TEMP_FILE_NAME)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    fun cleanupStaleApks() {
        tempFile.delete()
        apkFile.delete()
    }

    suspend fun checkForUpdate(): State = withContext(Dispatchers.IO) {
        if (downloadJob?.isActive == true) {
            return@withContext _state.value
        }
        _state.value = State.Checking
        val result =
            runCatching {
                val releaseJson =
                    fetchText(
                        url = LATEST_RELEASE_API_URL,
                        accept = "application/vnd.github+json",
                    )
                val release = AppUpdateProtocol.parseRelease(releaseJson)
                val manifest =
                    AppUpdateProtocol.findManifestAsset(release)?.let { asset ->
                        val manifestJson = fetchText(asset.browserDownloadUrl)
                        AppUpdateProtocol.parseManifest(manifestJson)
                    }
                        ?: AppUpdateProtocol.fallbackManifestFromRelease(release)
                        ?: throw IOException(appContext.getString(R.string.app_update_no_apk_asset))

                val isNewer =
                    AppUpdateProtocol.isNewerVersion(
                        remote = manifest,
                        localVersionCode = BuildConfig.VERSION_CODE,
                        localVersionName = BuildConfig.VERSION_NAME,
                    )
                if (isNewer) {
                    State.Available(manifest)
                } else {
                    cleanupStaleApks()
                    State.UpToDate(
                        currentVersionName = BuildConfig.VERSION_NAME,
                        latestVersionName = manifest.versionName,
                    )
                }
            }.getOrElse { e ->
                Timber.w(e, "Failed to check app update")
                State.Failed(e.message ?: e.javaClass.simpleName)
            }
        _state.value = result
        result
    }

    fun startDownload(
        manifest: UpdateManifest,
        onReadyToInstall: ((File) -> Unit)? = null,
    ) {
        if (downloadJob?.isActive == true) return
        downloadJob =
            TrimeApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
                runDownload(manifest, onReadyToInstall)
            }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        tempFile.delete()
        notificationManager.cancel(NOTIFY_ID)
        val current = _state.value
        _state.value =
            if (current is State.Downloading) {
                State.Available(current.manifest)
            } else {
                State.Idle
            }
    }

    fun canInstallPackages(context: Context): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.packageManager.canRequestPackageInstalls()
    } else {
        true
    }

    @SuppressLint("UseKtx")
    fun buildUnknownSourcesIntent(context: Context): Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    } else {
        Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildInstallIntent(
        context: Context,
        file: File,
    ): Intent {
        val uri =
            FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                file,
            )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private suspend fun runDownload(
        manifest: UpdateManifest,
        onReadyToInstall: ((File) -> Unit)?,
    ) {
        ensureChannel()
        val candidates = AppUpdateProtocol.buildDownloadCandidates(manifest)
        if (candidates.isEmpty()) {
            val msg = appContext.getString(R.string.app_update_no_apk_asset)
            _state.value = State.Failed(msg)
            showFailureNotification(msg)
            downloadJob = null
            return
        }

        var lastError = ""
        try {
            var downloaded = false
            for (url in candidates) {
                coroutineContext.ensureActive()
                Timber.i("Downloading app update %s from %s", manifest.versionName, url)
                try {
                    downloadAndVerify(manifest, url)
                    downloaded = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "App update download failed from %s", url)
                    tempFile.delete()
                    lastError = e.message ?: e.javaClass.simpleName
                }
            }

            if (!downloaded) {
                val msg = lastError.ifBlank { appContext.getString(R.string.app_update_failed_generic) }
                _state.value = State.Failed(msg)
                showFailureNotification(msg)
                return
            }

            promoteTempFile()
            val readyFile = apkFile
            _state.value = State.ReadyToInstall(manifest, readyFile)
            showReadyNotification(manifest.versionName)
            if (onReadyToInstall != null) {
                withContext(Dispatchers.Main) {
                    onReadyToInstall(readyFile)
                }
            }
        } catch (e: CancellationException) {
            tempFile.delete()
            notificationManager.cancel(NOTIFY_ID)
            _state.value = State.Available(manifest)
            throw e
        } catch (e: Exception) {
            Timber.e(e, "App update failed")
            tempFile.delete()
            val msg = e.message ?: e.javaClass.simpleName
            _state.value = State.Failed(msg)
            showFailureNotification(msg)
        } finally {
            downloadJob = null
        }
    }

    private suspend fun downloadAndVerify(
        manifest: UpdateManifest,
        url: String,
    ) {
        updatesDir.mkdirs()
        cleanupStaleApks()
        val tmp = tempFile

        val connection = openWithRedirects(url, readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS)
        try {
            val contentLength =
                connection
                    .getHeaderField("Content-Length")
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
                    ?: manifest.size
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastNotifyTime = 0L
            var lastPercent = -1

            _state.value = State.Downloading(manifest, 0L, contentLength)
            showProgressNotification(manifest.versionName, 0, 0L, contentLength)

            connection.inputStream.use { input ->
                tmp.outputStream().buffered(BUFFER_SIZE).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        val percent =
                            if (contentLength > 0L) {
                                ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                        if (percent != lastPercent &&
                            (now - lastNotifyTime >= PROGRESS_INTERVAL_MS || percent == 100)
                        ) {
                            lastNotifyTime = now
                            lastPercent = percent
                            _state.value = State.Downloading(manifest, downloaded, contentLength)
                            showProgressNotification(manifest.versionName, percent, downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            if (manifest.sha256.isNotBlank()) {
                val actualSha256 =
                    digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
                if (!AppUpdateProtocol.isChecksumMatch(actualSha256, manifest.sha256)) {
                    throw IOException("SHA-256 mismatch: $actualSha256")
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun promoteTempFile() {
        val target = apkFile
        val tmp = tempFile
        if (target.exists() && !target.delete()) {
            Timber.w("Failed to delete previous cached update APK before rename")
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun fetchText(
        url: String,
        accept: String? = null,
    ): String {
        val connection = openWithRedirects(url, accept = accept, readTimeoutMs = READ_TIMEOUT_MS)
        return try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openWithRedirects(
        initialUrl: String,
        accept: String? = null,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            val connection =
                (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = readTimeoutMs
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Trime-Wanxiang/${BuildConfig.VERSION_NAME}")
                    if (!accept.isNullOrBlank()) {
                        setRequestProperty("Accept", accept)
                    }
                }
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("HTTP $code without Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else if (code in 200..299) {
                return connection
            } else {
                connection.disconnect()
                throw IOException("HTTP $code")
            }
        }
        throw IOException("Too many redirects")
    }

    private fun ensureChannel() {
        createNotificationChannel(
            CHANNEL_ID,
            appContext.getString(R.string.app_update_title),
        )
    }

    @SuppressLint("MissingPermission")
    private fun showProgressNotification(
        versionName: String,
        percent: Int,
        downloadedBytes: Long,
        totalBytes: Long,
    ) {
        val text =
            appContext.getString(
                R.string.app_update_downloading_summary,
                versionName,
                percent,
                formatMiB(downloadedBytes),
                formatMiB(totalBytes),
            )
        NotificationCompat
            .Builder(appContext, CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.app_update_title))
            .setSmallIcon(R.drawable.ic_baseline_refresh_reversed_24)
            .setContentText(text)
            .setProgress(100, percent, totalBytes <= 0L)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
            .let { notificationManager.notify(NOTIFY_ID, it) }
    }

    @SuppressLint("MissingPermission")
    private fun showReadyNotification(versionName: String) {
        NotificationCompat
            .Builder(appContext, CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.app_update_title))
            .setSmallIcon(R.drawable.ic_baseline_refresh_reversed_24)
            .setColor(Color.GREEN)
            .setContentText(appContext.getString(R.string.app_update_ready_summary, versionName))
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
            .let { notificationManager.notify(NOTIFY_ID, it) }
    }

    @SuppressLint("MissingPermission")
    private fun showFailureNotification(reason: String) {
        NotificationCompat
            .Builder(appContext, CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.app_update_title))
            .setSmallIcon(R.drawable.ic_baseline_warning_24)
            .setColor(Color.YELLOW)
            .setContentText(appContext.getString(R.string.app_update_failed_summary, reason))
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
            .let { notificationManager.notify(NOTIFY_ID, it) }
    }

    fun formatMiB(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))
}
