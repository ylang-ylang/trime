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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import splitties.systemservices.notificationManager
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

object AppUpdateManager {
    private const val UPDATES_DIR_NAME = "updates"

    private const val CHANNEL_ID = "app-update"
    private const val NOTIFY_ID = 2342

    const val MANIFEST_CONNECT_TIMEOUT_MS = 8_000L
    const val MANIFEST_READ_TIMEOUT_MS = 8_000L
    const val MANIFEST_CALL_TIMEOUT_MS = 10_000L
    const val COMPARISON_GRACE_WINDOW_MS = 2_500L
    const val DOWNLOAD_CONNECT_TIMEOUT_MS = 10_000L
    const val DOWNLOAD_READ_TIMEOUT_MS = 60_000L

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
            val sourceLabel: String = "",
            val downloadUrls: List<String> = AppUpdateProtocol.buildDownloadCandidates(manifest),
        ) : State

        data class Downloading(
            val manifest: UpdateManifest,
            val downloadedBytes: Long,
            val totalBytes: Long,
            val sourceLabel: String = "",
            val downloadUrls: List<String> = AppUpdateProtocol.buildDownloadCandidates(manifest),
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
            val sourceLabel: String = "",
            val downloadUrls: List<String> = AppUpdateProtocol.buildDownloadCandidates(manifest),
        ) : State

        data class Failed(
            val reason: String,
        ) : State
    }

    private val baseHttpClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val updatesDir: File
        get() = File(appContext.cacheDir, UPDATES_DIR_NAME)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    private val activeDownloadCall = AtomicReference<Call?>(null)

    private fun defaultUserAgent(): String = "Trime-Wanxiang/${BuildConfig.VERSION_NAME}"

    internal fun buildCheckClient(
        client: OkHttpClient = baseHttpClient,
        connectTimeoutMs: Long = MANIFEST_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = MANIFEST_READ_TIMEOUT_MS,
        callTimeoutMs: Long = MANIFEST_CALL_TIMEOUT_MS,
    ): OkHttpClient = client
        .newBuilder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    internal fun buildDownloadClient(
        client: OkHttpClient = baseHttpClient,
        connectTimeoutMs: Long = DOWNLOAD_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = DOWNLOAD_READ_TIMEOUT_MS,
    ): OkHttpClient = client
        .newBuilder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(0L, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun cleanupStaleApks() {
        cleanupDirectory(updatesDir)
    }

    private fun cleanupDirectory(dir: File) {
        dir.listFiles()?.forEach { existing ->
            if (existing.isFile) {
                runCatching { existing.delete() }
            }
        }
    }

    private fun cleanupPartFiles(dir: File) {
        dir.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.name.endsWith(".part")) {
                runCatching { existing.delete() }
            }
        }
    }

    /**
     * Concurrently fetches all configured [releaseSources] and cancels remaining slow requests
     * once [graceWindowMs] elapses after the first valid manifest arrives.
     */
    internal suspend fun fetchReleaseSources(
        releaseSources: List<ReleaseSource> = AppUpdateProtocol.DEFAULT_RELEASE_SOURCES,
        client: OkHttpClient = baseHttpClient,
        graceWindowMs: Long = COMPARISON_GRACE_WINDOW_MS,
        allowLoopbackHttp: Boolean = false,
    ): List<SourceFetchResult> = withContext(Dispatchers.IO) {
        if (releaseSources.isEmpty()) return@withContext emptyList()

        val checkClient = buildCheckClient(client)
        val fetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val channel = Channel<Pair<Int, SourceFetchResult>>(releaseSources.size)
        val activeCalls = CopyOnWriteArrayList<Call>()
        val startAllNs = System.nanoTime()
        val userAgent = defaultUserAgent()

        val jobs =
            releaseSources.mapIndexed { index, source ->
                fetchScope.launch {
                    val startNs = System.nanoTime()
                    val outcome =
                        try {
                            val request =
                                Request
                                    .Builder()
                                    .url(source.manifestUrl)
                                    .header("User-Agent", userAgent)
                                    .header("Accept", "application/json")
                                    .get()
                                    .build()
                            val call = checkClient.newCall(request)
                            activeCalls.add(call)
                            try {
                                call.execute().use { response ->
                                    val latencyMs =
                                        TimeUnit.NANOSECONDS
                                            .toMillis(System.nanoTime() - startNs)
                                            .coerceAtLeast(0L)
                                    if (!response.isSuccessful) {
                                        SourceFetchResult(
                                            source = source,
                                            latencyMs = latencyMs,
                                            error = "HTTP ${response.code}",
                                        )
                                    } else {
                                        val body = response.body?.string().orEmpty()
                                        val manifest = AppUpdateProtocol.parseManifest(body)
                                        if (!AppUpdateProtocol.isManifestValid(manifest, allowLoopbackHttp)) {
                                            SourceFetchResult(
                                                source = source,
                                                latencyMs = latencyMs,
                                                error = "Invalid manifest",
                                            )
                                        } else {
                                            SourceFetchResult(
                                                source = source,
                                                manifest = manifest,
                                                latencyMs = latencyMs,
                                            )
                                        }
                                    }
                                }
                            } finally {
                                activeCalls.remove(call)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val latencyMs =
                                TimeUnit.NANOSECONDS
                                    .toMillis(System.nanoTime() - startNs)
                                    .coerceAtLeast(0L)
                            val msg = e.message?.ifBlank { null } ?: e.javaClass.simpleName
                            SourceFetchResult(
                                source = source,
                                latencyMs = latencyMs,
                                error = msg,
                            )
                        }
                    channel.trySend(index to outcome)
                }
            }

        val settled = HashMap<Int, SourceFetchResult>(releaseSources.size)
        var firstValidAtNs: Long? = null
        try {
            while (settled.size < releaseSources.size) {
                val received =
                    if (firstValidAtNs == null) {
                        channel.receive()
                    } else {
                        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstValidAtNs)
                        val remainingMs = graceWindowMs - elapsedMs
                        if (remainingMs <= 0L) {
                            null
                        } else {
                            withTimeoutOrNull(remainingMs) { channel.receive() }
                        }
                    } ?: break

                settled[received.first] = received.second
                if (firstValidAtNs == null &&
                    received.second.error == null &&
                    received.second.manifest != null
                ) {
                    firstValidAtNs = System.nanoTime()
                }
            }
        } finally {
            for (call in activeCalls) {
                runCatching { call.cancel() }
            }
            for (job in jobs) {
                job.cancel()
            }
            fetchScope.cancel()
            channel.close()
        }

        val totalElapsedMs =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startAllNs).coerceAtLeast(0L)
        releaseSources.mapIndexed { index, source ->
            settled[index]
                ?: SourceFetchResult(
                    source = source,
                    latencyMs = totalElapsedMs,
                    error = "timeout",
                )
        }
    }

    /**
     * Resolves the best available update by racing [releaseSources] concurrently, falling back
     * to a single short-timeout GitHub Releases API request only when every direct source fails.
     */
    internal suspend fun resolveLatestUpdate(
        releaseSources: List<ReleaseSource> = AppUpdateProtocol.DEFAULT_RELEASE_SOURCES,
        apiFallbackUrl: String? = AppUpdateProtocol.LATEST_RELEASE_API_URL,
        client: OkHttpClient = baseHttpClient,
        graceWindowMs: Long = COMPARISON_GRACE_WINDOW_MS,
        allowLoopbackHttp: Boolean = false,
        noApkAssetMessage: String = "No installable APK found in latest release",
    ): SelectedUpdate = withContext(Dispatchers.IO) {
        val outcomes =
            fetchReleaseSources(
                releaseSources = releaseSources,
                client = client,
                graceWindowMs = graceWindowMs,
                allowLoopbackHttp = allowLoopbackHttp,
            )
        val selected = AppUpdateProtocol.selectBestUpdate(outcomes, allowLoopbackHttp = allowLoopbackHttp)
        if (selected != null) {
            Timber.i(
                "Update check raced %d sources -> picked %s (%dms, v%s, %d download URLs)",
                outcomes.size,
                selected.source.label,
                selected.latencyMs,
                selected.manifest.versionName,
                selected.downloadUrls.size,
            )
            return@withContext selected
        }

        val directErrors =
            outcomes
                .mapNotNull { outcome ->
                    outcome.error?.ifBlank { null }?.let { "${outcome.source.label}: $it" }
                }.joinToString("; ")
        Timber.w(
            "All direct update manifest sources failed (%s), falling back to GitHub Releases API",
            directErrors,
        )

        val fallbackUrl =
            apiFallbackUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IOException(directErrors.ifBlank { "Update check failed" })

        val checkClient = buildCheckClient(client)
        val startNs = System.nanoTime()
        val releaseJson =
            executeGetText(
                client = checkClient,
                url = fallbackUrl,
                accept = "application/vnd.github+json",
            )
        val release = AppUpdateProtocol.parseRelease(releaseJson)
        val manifest =
            AppUpdateProtocol.findManifestAsset(release)?.let { asset ->
                val manifestJson = executeGetText(client = checkClient, url = asset.browserDownloadUrl)
                AppUpdateProtocol.parseManifest(manifestJson)
            }
                ?: AppUpdateProtocol.fallbackManifestFromRelease(release)
                ?: throw IOException(noApkAssetMessage)

        val downloadUrls =
            AppUpdateProtocol.buildDownloadCandidates(manifest, allowLoopbackHttp = allowLoopbackHttp)
        if (downloadUrls.isEmpty()) {
            throw IOException(noApkAssetMessage)
        }
        val latencyMs =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
        SelectedUpdate(
            source = ReleaseSource(id = "github-api", label = "GitHub", manifestUrl = fallbackUrl),
            manifest = manifest,
            latencyMs = latencyMs,
            downloadUrls = downloadUrls,
        )
    }

    suspend fun checkForUpdate(): State = withContext(Dispatchers.IO) {
        if (downloadJob?.isActive == true) {
            return@withContext _state.value
        }
        _state.value = State.Checking
        val result =
            runCatching {
                val selected =
                    resolveLatestUpdate(
                        noApkAssetMessage = appContext.getString(R.string.app_update_no_apk_asset),
                    )
                val isNewer =
                    AppUpdateProtocol.isNewerVersion(
                        remote = selected.manifest,
                        localVersionCode = BuildConfig.VERSION_CODE,
                        localVersionName = BuildConfig.VERSION_NAME,
                    )
                if (isNewer) {
                    State.Available(
                        manifest = selected.manifest,
                        sourceLabel = selected.source.label,
                        downloadUrls = selected.downloadUrls,
                    )
                } else {
                    cleanupStaleApks()
                    State.UpToDate(
                        currentVersionName = BuildConfig.VERSION_NAME,
                        latestVersionName = selected.manifest.versionName,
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
        downloadUrls: List<String> = AppUpdateProtocol.buildDownloadCandidates(manifest),
        sourceLabel: String = "",
        onReadyToInstall: ((File) -> Unit)? = null,
    ) {
        if (downloadJob?.isActive == true) return
        downloadJob =
            TrimeApplication.getInstance().coroutineScope.launch(Dispatchers.IO) {
                runDownload(manifest, downloadUrls, sourceLabel, onReadyToInstall)
            }
    }

    fun cancelDownload() {
        activeDownloadCall.getAndSet(null)?.cancel()
        downloadJob?.cancel()
        downloadJob = null
        cleanupPartFiles(updatesDir)
        notificationManager.cancel(NOTIFY_ID)
        val current = _state.value
        _state.value =
            if (current is State.Downloading) {
                State.Available(
                    manifest = current.manifest,
                    sourceLabel = current.sourceLabel,
                    downloadUrls = current.downloadUrls,
                )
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

    /**
     * Downloads and SHA-256 verifies the update APK into [updatesDir]:
     * - Sanitizes target filename from `manifest.apkName` (fallback `trime-update.apk`) to prevent
     *   path traversal.
     * - Reuses existing cached file immediately if SHA-256 already matches.
     * - Cleans stale cache files, then tries [downloadUrls] sequentially, writing to
     *   `${target.name}.part` with streaming SHA-256 and atomic promotion via `renameTo`
     *   (fallback `copyTo`).
     * - Any single-source failure deletes `.part` immediately and falls back to the next URL.
     */
    internal suspend fun downloadApkToDir(
        updatesDir: File,
        manifest: UpdateManifest,
        downloadUrls: List<String> = AppUpdateProtocol.buildDownloadCandidates(manifest),
        client: OkHttpClient = baseHttpClient,
        allowLoopbackHttp: Boolean = false,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        updatesDir.mkdirs()
        val safeFileName =
            AppUpdateProtocol.sanitizeApkFileName(
                manifest.apkName.ifBlank { AppUpdateProtocol.DEFAULT_APK_FILE_NAME },
            )
        val targetFile = File(updatesDir, safeFileName)

        if (manifest.sha256.isNotBlank() &&
            AppUpdateProtocol.isFileChecksumValid(targetFile, manifest.sha256)
        ) {
            Timber.i("Reusing verified cached update APK: %s", targetFile.name)
            return@withContext targetFile
        }

        val candidates =
            downloadUrls
                .map { it.trim() }
                .filter { AppUpdateProtocol.isValidApkUrl(it, allowLoopbackHttp) }
                .distinct()
        if (candidates.isEmpty()) {
            throw IOException("No installable APK found in latest release")
        }

        cleanupDirectory(updatesDir)

        val downloadClient = buildDownloadClient(client)
        val partFile = File(updatesDir, "${targetFile.name}.part")
        var lastError: Exception? = null

        for ((index, url) in candidates.withIndex()) {
            coroutineContext.ensureActive()
            partFile.delete()
            Timber.i(
                "Downloading app update %s (%d/%d) from %s",
                manifest.versionName,
                index + 1,
                candidates.size,
                url,
            )
            try {
                downloadSingleCandidate(
                    client = downloadClient,
                    url = url,
                    partFile = partFile,
                    manifest = manifest,
                    onProgress = onProgress,
                )

                if (targetFile.exists() && !targetFile.delete()) {
                    Timber.w("Failed to delete previous cached update APK before rename")
                }
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                return@withContext targetFile
            } catch (e: CancellationException) {
                partFile.delete()
                throw e
            } catch (e: Exception) {
                partFile.delete()
                lastError = e
                Timber.w(e, "App update download failed from %s", url)
                if (index + 1 < candidates.size) {
                    onProgress?.invoke(0L, manifest.size)
                }
            }
        }

        throw lastError ?: IOException("Update download failed")
    }

    private suspend fun downloadSingleCandidate(
        client: OkHttpClient,
        url: String,
        partFile: File,
        manifest: UpdateManifest,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)?,
    ) {
        val request =
            Request
                .Builder()
                .url(url)
                .header("User-Agent", defaultUserAgent())
                .get()
                .build()
        val call = client.newCall(request)
        activeDownloadCall.set(call)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty download response")
                val contentLength =
                    body.contentLength().takeIf { it > 0L } ?: manifest.size
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastNotifyTime = 0L
                var lastPercent = -1

                onProgress?.invoke(0L, contentLength)

                body.byteStream().use { input ->
                    partFile.outputStream().buffered(BUFFER_SIZE).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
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
                                onProgress?.invoke(downloaded, contentLength)
                            }
                        }
                        output.flush()
                    }
                }

                if (downloaded <= 0L || partFile.length() <= 0L) {
                    throw IOException("Downloaded APK is empty")
                }

                if (manifest.sha256.isNotBlank()) {
                    val actualSha256 =
                        digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
                    if (!AppUpdateProtocol.isChecksumMatch(actualSha256, manifest.sha256)) {
                        throw IOException("SHA-256 mismatch: $actualSha256")
                    }
                }
            }
        } finally {
            activeDownloadCall.compareAndSet(call, null)
        }
    }

    private suspend fun runDownload(
        manifest: UpdateManifest,
        downloadUrls: List<String>,
        sourceLabel: String,
        onReadyToInstall: ((File) -> Unit)?,
    ) {
        ensureChannel()
        val effectiveCandidates =
            downloadUrls
                .map { it.trim() }
                .filter { AppUpdateProtocol.isValidApkUrl(it) }
                .distinct()
        if (effectiveCandidates.isEmpty()) {
            val msg = appContext.getString(R.string.app_update_no_apk_asset)
            _state.value = State.Failed(msg)
            showFailureNotification(msg)
            downloadJob = null
            return
        }

        try {
            val readyFile =
                downloadApkToDir(
                    updatesDir = updatesDir,
                    manifest = manifest,
                    downloadUrls = effectiveCandidates,
                    onProgress = { downloadedBytes, totalBytes ->
                        val percent =
                            if (totalBytes > 0L) {
                                ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                        _state.value =
                            State.Downloading(
                                manifest = manifest,
                                downloadedBytes = downloadedBytes,
                                totalBytes = totalBytes,
                                sourceLabel = sourceLabel,
                                downloadUrls = effectiveCandidates,
                            )
                        showProgressNotification(
                            versionName = manifest.versionName,
                            percent = percent,
                            downloadedBytes = downloadedBytes,
                            totalBytes = totalBytes,
                        )
                    },
                )

            _state.value =
                State.ReadyToInstall(
                    manifest = manifest,
                    apkFile = readyFile,
                    sourceLabel = sourceLabel,
                    downloadUrls = effectiveCandidates,
                )
            showReadyNotification(manifest.versionName)
            if (onReadyToInstall != null) {
                withContext(Dispatchers.Main) {
                    onReadyToInstall(readyFile)
                }
            }
        } catch (e: CancellationException) {
            cleanupPartFiles(updatesDir)
            notificationManager.cancel(NOTIFY_ID)
            _state.value =
                State.Available(
                    manifest = manifest,
                    sourceLabel = sourceLabel,
                    downloadUrls = effectiveCandidates,
                )
            throw e
        } catch (e: Exception) {
            Timber.e(e, "App update failed")
            cleanupPartFiles(updatesDir)
            val msg =
                e.message?.ifBlank { null }
                    ?: appContext.getString(R.string.app_update_failed_generic)
            _state.value = State.Failed(msg)
            showFailureNotification(msg)
        } finally {
            downloadJob = null
        }
    }

    private fun executeGetText(
        client: OkHttpClient,
        url: String,
        accept: String? = null,
    ): String {
        val builder =
            Request
                .Builder()
                .url(url)
                .header("User-Agent", defaultUserAgent())
                .get()
        if (!accept.isNullOrBlank()) {
            builder.header("Accept", accept)
        }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            return response.body?.string() ?: throw IOException("Empty response")
        }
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
