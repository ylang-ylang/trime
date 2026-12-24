/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import android.annotation.SuppressLint
import android.graphics.Color
import androidx.core.app.NotificationCompat
import com.osfans.trime.R
import com.osfans.trime.TrimeApplication
import com.osfans.trime.daemon.RimeDaemon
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

object GrammarModelManager {
    const val MODEL_FILE_NAME = "wanxiang-lts-zh-hans.gram"
    private const val TEMP_FILE_NAME = "$MODEL_FILE_NAME.tmp"
    private const val EXPECTED_SHA256 =
        "f524299e34277883f36068ec2cd036bac91d16656c39f66279c91408aa0a742b"
    private const val EXPECTED_SIZE_BYTES = 383_997_996L

    private const val CHANNEL_ID = "grammar-model"
    private const val NOTIFY_ID = 2341
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_REDIRECTS = 5
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 500L

    private data class Mirror(
        val labelRes: Int,
        val url: String,
    )

    private val mirrors =
        listOf(
            Mirror(
                R.string.grammar_model_mirror_cnb,
                "https://cnb.cool/amzxyz/rime-wanxiang/-/releases/download/model/$MODEL_FILE_NAME",
            ),
            Mirror(
                R.string.grammar_model_mirror_github,
                "https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/$MODEL_FILE_NAME",
            ),
        )

    sealed interface State {
        data class Ready(
            val sizeBytes: Long,
        ) : State

        data object NotInstalled : State

        data class Downloading(
            val mirrorLabelRes: Int,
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

        data object Deploying : State

        data class Failed(
            val reason: String,
        ) : State
    }

    val modelFile: File
        get() = File(DataManager.userDataDir, MODEL_FILE_NAME)

    private val tempFile: File
        get() = File(DataManager.userDataDir, TEMP_FILE_NAME)

    private val _state = MutableStateFlow(currentFileState())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun refreshState() {
        if (activeJob?.isActive == true) return
        _state.value = currentFileState()
    }

    fun isInstalled(): Boolean = modelFile.isFile && modelFile.length() > 0L

    fun startDownload() {
        if (activeJob?.isActive == true) return
        activeJob =
            TrimeApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
                runDownloadAndDeploy()
            }
    }

    fun cancelDownload() {
        activeJob?.cancel()
        activeJob = null
        tempFile.delete()
        notificationManager.cancel(NOTIFY_ID)
        _state.value = currentFileState()
    }

    suspend fun removeModel(): Boolean = withContext(Dispatchers.IO) {
        if (activeJob?.isActive == true) return@withContext false
        val deleted = !modelFile.exists() || modelFile.delete()
        tempFile.delete()
        if (deleted) {
            _state.value = State.Deploying
            runCatching { deployRime() }
                .onFailure { Timber.w(it, "Deploy after removing grammar model failed") }
        }
        _state.value = currentFileState()
        deleted
    }

    private fun currentFileState(): State = if (isInstalled()) {
        State.Ready(modelFile.length())
    } else {
        State.NotInstalled
    }

    private suspend fun runDownloadAndDeploy() {
        ensureChannel()
        var lastError = ""
        try {
            var verified = false
            for (mirror in mirrors) {
                coroutineContext.ensureActive()
                val mirrorName = appContext.getString(mirror.labelRes)
                Timber.i("Downloading grammar model from %s (%s)", mirrorName, mirror.url)
                try {
                    downloadAndVerify(mirror)
                    verified = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Mirror %s failed for grammar model", mirrorName)
                    tempFile.delete()
                    lastError = "$mirrorName: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            if (!verified) {
                val message =
                    lastError.ifBlank {
                        appContext.getString(R.string.grammar_model_download_failed_generic)
                    }
                _state.value = State.Failed(message)
                showFailureNotification(message)
                return
            }

            promoteTempFile()
            _state.value = State.Deploying
            showDeployingNotification()
            deployRime()
            _state.value = State.Ready(modelFile.length())
            showSuccessNotification()
        } catch (e: CancellationException) {
            tempFile.delete()
            notificationManager.cancel(NOTIFY_ID)
            _state.value = currentFileState()
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Grammar model installation failed")
            tempFile.delete()
            val message = e.message ?: e.javaClass.simpleName
            _state.value = State.Failed(message)
            showFailureNotification(message)
        } finally {
            activeJob = null
        }
    }

    private suspend fun downloadAndVerify(mirror: Mirror) {
        DataManager.userDataDir.mkdirs()
        val tmp = tempFile
        if (tmp.exists()) tmp.delete()

        val connection = openWithRedirects(mirror.url)
        try {
            val contentLength =
                connection
                    .getHeaderField("Content-Length")
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
                    ?: EXPECTED_SIZE_BYTES
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastNotifyTime = 0L
            var lastPercent = -1

            _state.value = State.Downloading(mirror.labelRes, 0L, contentLength)
            showProgressNotification(mirror.labelRes, 0, 0L, contentLength)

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
                            ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                        if (percent != lastPercent &&
                            (now - lastNotifyTime >= PROGRESS_INTERVAL_MS || percent == 100)
                        ) {
                            lastNotifyTime = now
                            lastPercent = percent
                            _state.value =
                                State.Downloading(mirror.labelRes, downloaded, contentLength)
                            showProgressNotification(mirror.labelRes, percent, downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            val actualSha256 =
                digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
            if (!actualSha256.equals(EXPECTED_SHA256, ignoreCase = true)) {
                throw IOException("SHA-256 mismatch: $actualSha256")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openWithRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            val connection =
                (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Trime-Wanxiang")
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

    private fun promoteTempFile() {
        val target = modelFile
        val tmp = tempFile
        if (target.exists() && !target.delete()) {
            Timber.w("Failed to remove previous grammar model before rename")
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private suspend fun deployRime() {
        val sessionName = "GrammarModelManager"
        val rime = RimeDaemon.createSession(sessionName)
        try {
            rime.runOnReady { deploy() }
        } finally {
            RimeDaemon.destroySession(sessionName)
        }
    }

    private fun ensureChannel() {
        createNotificationChannel(
            CHANNEL_ID,
            appContext.getString(R.string.grammar_model_title),
        )
    }

    @SuppressLint("MissingPermission")
    private fun showProgressNotification(
        mirrorLabelRes: Int,
        percent: Int,
        downloadedBytes: Long,
        totalBytes: Long,
    ) {
        val mirrorLabel = appContext.getString(mirrorLabelRes)
        val text =
            appContext.getString(
                R.string.grammar_model_downloading_summary,
                mirrorLabel,
                percent,
                formatMiB(downloadedBytes),
                formatMiB(totalBytes),
            )
        NotificationCompat
            .Builder(appContext, CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.grammar_model_title))
            .setSmallIcon(R.drawable.ic_baseline_refresh_reversed_24)
            .setContentText(text)
            .setProgress(100, percent, false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
            .let { notificationManager.notify(NOTIFY_ID, it) }
    }

    @SuppressLint("MissingPermission")
    private fun showDeployingNotification() {
        NotificationCompat
            .Builder(appContext, CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.grammar_model_title))
            .setSmallIcon(R.drawable.ic_baseline_refresh_reversed_24)
            .setContentText(appContext.getString(R.string.grammar_model_deploying_summary))
            .setProgress(0, 0, true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
            .let { notificationManager.notify(NOTIFY_ID, it) }
    }

    @SuppressLint("MissingPermission")
    private fun showSuccessNotification() {
        NotificationCompat
            .Builder(appContext, CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.grammar_model_title))
            .setSmallIcon(R.drawable.ic_baseline_refresh_reversed_24)
            .setColor(Color.GREEN)
            .setContentText(appContext.getString(R.string.grammar_model_ready_notification))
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
            .setContentTitle(appContext.getString(R.string.grammar_model_title))
            .setSmallIcon(R.drawable.ic_baseline_warning_24)
            .setColor(Color.YELLOW)
            .setContentText(
                appContext.getString(R.string.grammar_model_failed_summary, reason),
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
            .let { notificationManager.notify(NOTIFY_ID, it) }
    }

    fun formatMiB(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))
}
