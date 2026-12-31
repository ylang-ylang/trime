/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OkHttp-backed client for `raft-stt-sidecar`:
 * - Two-step permit auth (`POST /v1/permits`) with 1-hour reusable WS permit cache
 * - Streaming WebSocket (`WS /v1/stream`) with `Sec-WebSocket-Protocol: bearer.<permit>`
 * - Transparent single retry on `invalid_permit` / close `4003` with full PCM replay
 * - Automatic HTTP fallback (`POST /v1/dictate`) when WS drops unexpectedly
 * - Never logs raw API tokens or permits
 */
class VoiceSttClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    val permitCache: VoicePermitCache = VoicePermitCache(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val finalResultTimeoutMs: Long = VoiceProtocol.FINAL_RESULT_TIMEOUT_MS,
) {
    data class SessionConfig(
        val serverUrl: String,
        val apiToken: String,
        val mode: String,
        val enableRefine: Boolean,
        val hotwords: List<String> = emptyList(),
        val language: String = VoiceProtocol.DEFAULT_LANGUAGE,
    )

    sealed class VoiceError(val detail: String?) {
        class InvalidConfig(detail: String?) : VoiceError(detail)

        class AuthFailed(val httpCode: Int, detail: String?) : VoiceError(detail)

        class NetworkError(detail: String?) : VoiceError(detail)

        class ServerError(val code: String, detail: String?) : VoiceError(detail)

        class Timeout(detail: String? = null) : VoiceError(detail)

        class AudioTooLarge(detail: String? = null) : VoiceError(detail)
    }

    interface SessionListener {
        fun onReady() {}

        fun onPartialText(
            text: String,
            stableLen: Int,
            refined: Boolean,
        ) {}

        fun onFallbackBuffering() {}

        fun onFinalizing() {}

        fun onFinalText(text: String)

        fun onError(error: VoiceError)
    }

    data class ConnectionTestResult(
        val healthOk: Boolean,
        val codecs: List<String> = emptyList(),
        val healthError: String? = null,
        val tokenChecked: Boolean = false,
        val authOk: Boolean = false,
        val authHttpCode: Int? = null,
        val authError: String? = null,
    )

    interface StreamSession {
        fun sendAudioChunk(pcmBytes: ByteArray)

        fun finishAudio()

        fun cancel()
    }

    suspend fun testConnection(
        serverUrl: String,
        apiToken: String,
        enableRefine: Boolean,
    ): ConnectionTestResult = withContext(ioDispatcher) {
        val normalizedUrl =
            runCatching { VoiceProtocol.normalizeBaseUrl(serverUrl) }.getOrElse { e ->
                return@withContext ConnectionTestResult(
                    healthOk = false,
                    healthError = e.message ?: "Invalid URL",
                )
            }

        val healthRequest =
            Request
                .Builder()
                .url(VoiceProtocol.healthUrl(normalizedUrl))
                .get()
                .build()

        val healthResponse =
            try {
                httpClient.newCall(healthRequest).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext ConnectionTestResult(
                            healthOk = false,
                            healthError = "HTTP ${resp.code}",
                        )
                    }
                    VoiceProtocol.parseHealthResponse(bodyStr)
                }
            } catch (e: Exception) {
                Timber.w(e, "STT health check failed")
                return@withContext ConnectionTestResult(
                    healthOk = false,
                    healthError = e.message ?: e.javaClass.simpleName,
                )
            }

        if (!healthResponse.isHealthy) {
            val detail =
                healthResponse.status
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let { "Server reported status=$it" }
                    ?: "Server reported unhealthy"
            return@withContext ConnectionTestResult(
                healthOk = false,
                codecs = healthResponse.codecs,
                healthError = detail,
            )
        }

        val trimmedToken = apiToken.trim()
        if (trimmedToken.isEmpty()) {
            return@withContext ConnectionTestResult(
                healthOk = true,
                codecs = healthResponse.codecs,
                tokenChecked = false,
            )
        }

        val permitResult =
            issuePermit(
                baseUrl = normalizedUrl,
                apiToken = trimmedToken,
                mode = "ws",
                enableRefine = enableRefine,
                language = VoiceProtocol.DEFAULT_LANGUAGE,
            )

        permitResult.fold(
            onSuccess = { permit ->
                val cacheKey = VoicePermitCache.Key.from(normalizedUrl, trimmedToken, enableRefine)
                permitCache.put(cacheKey, permit)
                ConnectionTestResult(
                    healthOk = true,
                    codecs = healthResponse.codecs,
                    tokenChecked = true,
                    authOk = true,
                )
            },
            onFailure = { err ->
                val httpCode = (err as? PermitHttpException)?.code
                ConnectionTestResult(
                    healthOk = true,
                    codecs = healthResponse.codecs,
                    tokenChecked = true,
                    authOk = false,
                    authHttpCode = httpCode,
                    authError = err.message ?: err.javaClass.simpleName,
                )
            },
        )
    }

    /**
     * Starts a streaming session immediately and asynchronously establishes the permit + WebSocket.
     * Audio chunks passed to [StreamSession.sendAudioChunk] before the server sends `ready` are
     * buffered in order and flushed immediately upon `ready`, preventing first-syllable loss.
     */
    fun startSession(
        config: SessionConfig,
        listener: SessionListener,
    ): StreamSession {
        val session = ActiveStreamSession(config, listener)
        session.start()
        return session
    }

    private fun issuePermit(
        baseUrl: String,
        apiToken: String,
        mode: String,
        enableRefine: Boolean,
        language: String,
        onCallCreated: ((Call) -> Unit)? = null,
    ): Result<VoiceProtocol.PermitResponse> = try {
        val reqJson = VoiceProtocol.buildPermitRequest(mode = mode, enableRefine = enableRefine, language = language)
        val request =
            Request
                .Builder()
                .url(VoiceProtocol.permitsUrl(baseUrl))
                .header("Authorization", "Bearer $apiToken")
                .post(reqJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        val call = httpClient.newCall(request)
        onCallCreated?.invoke(call)
        call.execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = VoiceProtocol.parseHttpErrorMessage(bodyStr) ?: "HTTP ${resp.code}"
                Timber.w("Permit request (%s) failed with HTTP %d", mode, resp.code)
                Result.failure(PermitHttpException(resp.code, msg))
            } else {
                Result.success(VoiceProtocol.parsePermitResponse(bodyStr))
            }
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun dictateHttp(
        baseUrl: String,
        httpPermit: String,
        pcmBytes: ByteArray,
        onCallCreated: ((Call) -> Unit)? = null,
    ): Result<VoiceProtocol.DictateResponse> = try {
        val request =
            Request
                .Builder()
                .url(VoiceProtocol.dictateUrl(baseUrl))
                .header("Authorization", "Bearer $httpPermit")
                .header("X-Audio-Sample-Rate", VoiceProtocol.SAMPLE_RATE_HZ.toString())
                .post(pcmBytes.toRequestBody(PCM_MEDIA_TYPE))
                .build()
        val call = httpClient.newCall(request)
        onCallCreated?.invoke(call)
        call.execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = VoiceProtocol.parseHttpErrorMessage(bodyStr) ?: "HTTP ${resp.code}"
                Timber.w("HTTP dictate fallback failed with HTTP %d", resp.code)
                Result.failure(PermitHttpException(resp.code, msg))
            } else {
                Result.success(VoiceProtocol.parseDictateResponse(bodyStr))
            }
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    private class PermitHttpException(
        val code: Int,
        message: String,
    ) : IOException(message)

    private enum class SessionState {
        CONNECTING,
        READY,
        RECONNECTING,
        FALLBACK_BUFFERING,
        FALLBACK_RUNNING,
        COMPLETED,
        FAILED,
        CANCELLED,
    }

    private inner class ActiveStreamSession(
        private val config: SessionConfig,
        private val listener: SessionListener,
    ) : StreamSession {
        private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        private val lock = Any()

        private var state = SessionState.CONNECTING
        private var stopRequested = false
        private var stopFrameSent = false
        private var usedCachedPermit = false
        private var retriedAfterInvalidPermit = false
        private var fallbackAttempted = false

        private var currentGeneration = 0
        private var activeWs: WebSocket? = null
        private var activeCall: Call? = null
        private var currentPermit: String? = null
        private var timeoutJob: Job? = null

        private val recordedPcm = ByteArrayOutputStream(VoiceProtocol.CHUNK_BYTES * 16)
        private var bufferExceededLimit = false
        private val pendingChunks = ArrayDeque<ByteArray>()
        private var latestText: String = ""
        private var lastNonEmptyText: String = ""

        private lateinit var baseUrl: String
        private lateinit var trimmedToken: String
        private lateinit var cacheKey: VoicePermitCache.Key

        fun start() {
            trimmedToken = config.apiToken.trim()
            if (trimmedToken.isEmpty()) {
                failTerminal(VoiceError.InvalidConfig("API token is empty"))
                return
            }
            baseUrl =
                runCatching { VoiceProtocol.normalizeBaseUrl(config.serverUrl) }.getOrElse { e ->
                    failTerminal(VoiceError.InvalidConfig(e.message ?: "Invalid server URL"))
                    return
                }
            cacheKey = VoicePermitCache.Key.from(baseUrl, trimmedToken, config.enableRefine)

            scope.launch {
                connectWebSocket(forceRefreshPermit = false)
            }
        }

        override fun sendAudioChunk(pcmBytes: ByteArray) {
            if (pcmBytes.isEmpty()) return
            var failedGeneration: Int? = null
            synchronized(lock) {
                if (isTerminalLocked()) return
                appendRecordedPcmLocked(pcmBytes)
                when (state) {
                    SessionState.READY -> {
                        val ws = activeWs
                        if (ws == null || !ws.send(pcmBytes.toByteString())) {
                            failedGeneration = currentGeneration
                        }
                    }

                    SessionState.CONNECTING -> {
                        pendingChunks.addLast(pcmBytes.copyOf())
                    }

                    SessionState.RECONNECTING,
                    SessionState.FALLBACK_BUFFERING,
                    -> {
                        // Already stored in recordedPcm for full replay or HTTP fallback.
                    }

                    SessionState.FALLBACK_RUNNING,
                    SessionState.COMPLETED,
                    SessionState.FAILED,
                    SessionState.CANCELLED,
                    -> Unit
                }
            }
            failedGeneration?.let { gen ->
                handleWsUnexpectedDrop(gen, "WebSocket send failed")
            }
        }

        override fun finishAudio() {
            var shouldSendStopNow = false
            var wsToStop: WebSocket? = null
            var stopGeneration = 0
            var shouldStartFallbackNow = false
            var notifyFinalizing = false

            synchronized(lock) {
                if (isTerminalLocked() || stopRequested) return
                stopRequested = true
                notifyFinalizing = true
                when (state) {
                    SessionState.READY -> {
                        if (!stopFrameSent) {
                            stopFrameSent = true
                            shouldSendStopNow = true
                            wsToStop = activeWs
                            stopGeneration = currentGeneration
                        }
                    }

                    SessionState.FALLBACK_BUFFERING -> {
                        shouldStartFallbackNow = true
                    }

                    SessionState.CONNECTING,
                    SessionState.RECONNECTING,
                    -> {
                        // Stop frame will be sent immediately after `ready` drains queued PCM.
                    }

                    SessionState.FALLBACK_RUNNING,
                    SessionState.COMPLETED,
                    SessionState.FAILED,
                    SessionState.CANCELLED,
                    -> Unit
                }
            }

            if (notifyFinalizing) {
                listener.onFinalizing()
            }

            if (shouldStartFallbackNow) {
                triggerHttpFallback("WebSocket unavailable; using HTTP dictate")
                return
            }

            scheduleFinalTimeout()

            if (shouldSendStopNow) {
                val sent = wsToStop?.send(VoiceProtocol.buildStopFrame()) == true
                if (!sent) {
                    handleWsUnexpectedDrop(stopGeneration, "Failed to send stop frame")
                }
            }
        }

        override fun cancel() {
            val wsToCancel: WebSocket?
            val callToCancel: Call?
            synchronized(lock) {
                if (state == SessionState.CANCELLED) return
                state = SessionState.CANCELLED
                currentGeneration++
                wsToCancel = activeWs
                activeWs = null
                callToCancel = activeCall
                activeCall = null
                pendingChunks.clear()
                timeoutJob?.cancel()
                timeoutJob = null
            }
            callToCancel?.cancel()
            wsToCancel?.cancel()
            scope.cancel()
        }

        private fun isTerminalLocked(): Boolean = state == SessionState.COMPLETED ||
            state == SessionState.FAILED ||
            state == SessionState.CANCELLED

        private fun appendRecordedPcmLocked(chunk: ByteArray) {
            val remaining = VoiceProtocol.MAX_AUDIO_BUFFER_BYTES - recordedPcm.size()
            if (remaining <= 0) {
                bufferExceededLimit = true
                return
            }
            if (chunk.size <= remaining) {
                recordedPcm.write(chunk)
            } else {
                recordedPcm.write(chunk, 0, remaining)
                bufferExceededLimit = true
            }
        }

        private fun scheduleFinalTimeout() {
            synchronized(lock) {
                if (isTerminalLocked()) return
                timeoutJob?.cancel()
                timeoutJob =
                    scope.launch {
                        delay(finalResultTimeoutMs)
                        val shouldFallback: Boolean
                        synchronized(lock) {
                            if (isTerminalLocked()) return@launch
                            shouldFallback = !fallbackAttempted && recordedPcm.size() > 0
                        }
                        if (shouldFallback) {
                            Timber.w("WS final result timed out; attempting HTTP /v1/dictate fallback")
                            triggerHttpFallback("WS final result timeout")
                        } else {
                            failTerminal(VoiceError.Timeout("Timed out waiting for transcription result"))
                        }
                    }
            }
        }

        private suspend fun connectWebSocket(forceRefreshPermit: Boolean) {
            val permitAndCached: Pair<String, Boolean> =
                if (!forceRefreshPermit) {
                    val cached = permitCache.getValid(cacheKey)
                    if (cached != null) {
                        cached.permit to true
                    } else {
                        val issued = fetchWsPermit() ?: return
                        issued to false
                    }
                } else {
                    val issued = fetchWsPermit() ?: return
                    issued to false
                }

            val (permit, isCached) = permitAndCached
            val generation: Int
            synchronized(lock) {
                if (isTerminalLocked()) return
                currentGeneration++
                generation = currentGeneration
                usedCachedPermit = isCached
                currentPermit = permit
                stopFrameSent = false
            }

            val wsUrl = VoiceProtocol.toWebSocketUrl(baseUrl)
            val request =
                Request
                    .Builder()
                    .url(wsUrl)
                    .header("Sec-WebSocket-Protocol", VoiceProtocol.wsSubprotocol(permit))
                    .build()

            val wsListener =
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        val accepted =
                            synchronized(lock) {
                                if (isTerminalLocked() || generation != currentGeneration) {
                                    false
                                } else {
                                    activeWs = webSocket
                                    true
                                }
                            }
                        if (!accepted) {
                            webSocket.close(VoiceProtocol.WS_CLOSE_NORMAL, null)
                            return
                        }
                        val startFrame =
                            VoiceProtocol.buildStartFrame(
                                mode = config.mode,
                                hotwords = config.hotwords,
                                language = config.language,
                            )
                        if (!webSocket.send(startFrame)) {
                            handleWsUnexpectedDrop(generation, "Failed to send start frame")
                        }
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        if (!isActiveGeneration(generation)) return
                        val event =
                            runCatching { VoiceProtocol.parseServerEvent(text) }.getOrElse { e ->
                                Timber.w(e, "Failed to parse STT server event")
                                return
                            }
                        handleServerEvent(generation, webSocket, event)
                    }

                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        if (!isActiveGeneration(generation)) return
                        webSocket.close(code, null)
                        if (VoiceProtocol.isPermitRejectedCloseCode(code)) {
                            val fallbackReason =
                                if (code == VoiceProtocol.WS_CLOSE_PERMIT_EXPIRED) {
                                    VoiceProtocol.ERROR_CODE_PERMIT_EXPIRED
                                } else {
                                    VoiceProtocol.ERROR_CODE_INVALID_PERMIT
                                }
                            handleInvalidPermit(generation, reason.ifBlank { fallbackReason })
                        } else if (code != VoiceProtocol.WS_CLOSE_NORMAL) {
                            handleWsUnexpectedDrop(generation, "WS closing ($code): $reason")
                        }
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        if (!isActiveGeneration(generation)) return
                        if (VoiceProtocol.isPermitRejectedCloseCode(code)) {
                            val fallbackReason =
                                if (code == VoiceProtocol.WS_CLOSE_PERMIT_EXPIRED) {
                                    VoiceProtocol.ERROR_CODE_PERMIT_EXPIRED
                                } else {
                                    VoiceProtocol.ERROR_CODE_INVALID_PERMIT
                                }
                            handleInvalidPermit(generation, reason.ifBlank { fallbackReason })
                        } else if (code != VoiceProtocol.WS_CLOSE_NORMAL) {
                            handleWsUnexpectedDrop(generation, "WS closed ($code): $reason")
                        } else {
                            // Server closed 1000 without sending `done` first.
                            val completedAlready = synchronized(lock) { isTerminalLocked() }
                            if (!completedAlready) {
                                handleWsUnexpectedDrop(generation, "WS closed before done")
                            }
                        }
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        if (!isActiveGeneration(generation)) return
                        val httpCode = response?.code
                        Timber.w(t, "STT WebSocket failure (http=%s)", httpCode)
                        if (httpCode == 401 || httpCode == 403) {
                            handleInvalidPermit(generation, "HTTP $httpCode", httpCode = httpCode)
                        } else {
                            handleWsUnexpectedDrop(generation, t.message ?: t.javaClass.simpleName)
                        }
                    }
                }

            val ws = httpClient.newWebSocket(request, wsListener)
            synchronized(lock) {
                if (isTerminalLocked() || generation != currentGeneration) {
                    ws.cancel()
                    return
                }
                if (activeWs == null) {
                    activeWs = ws
                }
            }
        }

        private fun fetchWsPermit(): String? {
            val result =
                issuePermit(
                    baseUrl = baseUrl,
                    apiToken = trimmedToken,
                    mode = "ws",
                    enableRefine = config.enableRefine,
                    language = config.language,
                    onCallCreated = { call ->
                        synchronized(lock) {
                            if (isTerminalLocked()) {
                                call.cancel()
                            } else {
                                activeCall = call
                            }
                        }
                    },
                )
            synchronized(lock) {
                activeCall = null
                if (isTerminalLocked()) return null
            }
            return result.fold(
                onSuccess = { permit ->
                    permitCache.put(cacheKey, permit)
                    permit.permit
                },
                onFailure = { err ->
                    if (err is CancellationException) return null
                    if (err is PermitHttpException && (err.code == 401 || err.code == 403)) {
                        failTerminal(VoiceError.AuthFailed(err.code, err.message))
                    } else {
                        failTerminal(VoiceError.NetworkError(err.message ?: err.javaClass.simpleName))
                    }
                    null
                },
            )
        }

        private fun isActiveGeneration(generation: Int): Boolean = synchronized(lock) {
            !isTerminalLocked() && generation == currentGeneration
        }

        private fun handleServerEvent(
            generation: Int,
            webSocket: WebSocket,
            event: VoiceProtocol.ServerEvent,
        ) {
            when (event) {
                is VoiceProtocol.ServerEvent.Ready -> {
                    Timber.d("STT WS ready (session=%s)", event.sessionId)
                    var sendFailed = false
                    synchronized(lock) {
                        if (isTerminalLocked() || generation != currentGeneration) return
                        val replayAll = state == SessionState.RECONNECTING
                        if (replayAll) {
                            pendingChunks.clear()
                            val snapshot = recordedPcm.toByteArray()
                            var offset = 0
                            while (offset < snapshot.size) {
                                val len = minOf(VoiceProtocol.CHUNK_BYTES, snapshot.size - offset)
                                if (!webSocket.send(snapshot.toByteString(offset, len))) {
                                    sendFailed = true
                                    break
                                }
                                offset += len
                            }
                        } else {
                            while (pendingChunks.isNotEmpty()) {
                                val chunk = pendingChunks.removeFirst()
                                if (!webSocket.send(chunk.toByteString())) {
                                    sendFailed = true
                                    break
                                }
                            }
                        }
                        if (!sendFailed) {
                            state = SessionState.READY
                            if (stopRequested && !stopFrameSent) {
                                stopFrameSent = true
                                if (!webSocket.send(VoiceProtocol.buildStopFrame())) {
                                    sendFailed = true
                                }
                            }
                        }
                    }
                    if (sendFailed) {
                        handleWsUnexpectedDrop(generation, "Failed to flush buffered audio")
                    } else {
                        listener.onReady()
                    }
                }

                is VoiceProtocol.ServerEvent.Text -> {
                    synchronized(lock) {
                        if (isTerminalLocked() || generation != currentGeneration) return
                        latestText = event.text
                        if (event.text.isNotBlank()) {
                            lastNonEmptyText = event.text
                        }
                    }
                    listener.onPartialText(event.text, event.stableLen, event.refined)
                }

                is VoiceProtocol.ServerEvent.Done -> {
                    val finalText: String
                    val lastPreviewLen: Int
                    val wsToClose: WebSocket?
                    synchronized(lock) {
                        if (isTerminalLocked() || generation != currentGeneration) return
                        state = SessionState.COMPLETED
                        finalText = latestText
                        lastPreviewLen = lastNonEmptyText.length
                        wsToClose = activeWs
                        activeWs = null
                        timeoutJob?.cancel()
                        timeoutJob = null
                    }
                    Timber.i("STT WS done (finalLen=%d, lastPreviewLen=%d)", finalText.length, lastPreviewLen)
                    wsToClose?.close(VoiceProtocol.WS_CLOSE_NORMAL, null)
                    scope.cancel()
                    listener.onFinalText(finalText)
                }

                is VoiceProtocol.ServerEvent.Error -> {
                    Timber.w("STT WS error event: code=%s msg=%s", event.code, event.message)
                    if (VoiceProtocol.isPermitRejectedErrorCode(event.code)) {
                        handleInvalidPermit(generation, event.message.ifBlank { event.code })
                    } else {
                        handleWsUnexpectedDrop(
                            generation,
                            event.message.ifBlank { event.code },
                            serverErrorCode = event.code,
                        )
                    }
                }

                is VoiceProtocol.ServerEvent.Unknown -> {
                    Timber.d("Ignoring unknown STT deck event: %s", event.deck)
                }
            }
        }

        private fun handleInvalidPermit(
            generation: Int,
            detail: String,
            httpCode: Int = 401,
        ) {
            val wsToClose: WebSocket?
            val shouldRetry: Boolean
            val stalePermit: String?
            synchronized(lock) {
                if (isTerminalLocked() || generation != currentGeneration) return
                stalePermit = currentPermit
                wsToClose = activeWs
                activeWs = null
                shouldRetry = usedCachedPermit && !retriedAfterInvalidPermit
                if (shouldRetry) {
                    retriedAfterInvalidPermit = true
                    state = SessionState.RECONNECTING
                    currentGeneration++
                    pendingChunks.clear()
                }
            }
            if (stalePermit != null) {
                permitCache.invalidateIfMatches(cacheKey, stalePermit)
            } else {
                permitCache.invalidate(cacheKey)
            }
            wsToClose?.cancel()

            if (shouldRetry) {
                Timber.i("Cached STT permit rejected; refreshing permit and replaying recorded PCM")
                scope.launch {
                    connectWebSocket(forceRefreshPermit = true)
                }
            } else {
                failTerminal(VoiceError.AuthFailed(httpCode, detail))
            }
        }

        private fun handleWsUnexpectedDrop(
            generation: Int,
            reason: String,
            serverErrorCode: String? = null,
        ) {
            val wsToClose: WebSocket?
            var runFallbackNow = false
            var enterFallbackBuffering = false
            var failDirectly = false

            synchronized(lock) {
                if (isTerminalLocked() || generation != currentGeneration) return
                wsToClose = activeWs
                activeWs = null
                currentGeneration++
                pendingChunks.clear()

                when {
                    fallbackAttempted -> {
                        failDirectly = true
                    }

                    stopRequested -> {
                        if (recordedPcm.size() > 0) {
                            runFallbackNow = true
                        } else if (latestText.isNotBlank() || lastNonEmptyText.isNotBlank()) {
                            // Server sent partial text then dropped after stop with no audio buffer.
                            state = SessionState.COMPLETED
                            timeoutJob?.cancel()
                            timeoutJob = null
                        } else {
                            failDirectly = true
                        }
                    }

                    else -> {
                        // Still recording: keep capturing into recordedPcm, then use HTTP /v1/dictate on stop.
                        state = SessionState.FALLBACK_BUFFERING
                        enterFallbackBuffering = true
                    }
                }
            }

            wsToClose?.cancel()

            when {
                runFallbackNow -> triggerHttpFallback(reason)

                enterFallbackBuffering -> {
                    Timber.i("STT WS dropped during recording; continuing in local PCM buffer for HTTP fallback")
                    listener.onFallbackBuffering()
                }

                failDirectly -> {
                    val error =
                        if (!serverErrorCode.isNullOrBlank()) {
                            VoiceError.ServerError(serverErrorCode, reason)
                        } else {
                            VoiceError.NetworkError(reason)
                        }
                    failTerminal(error)
                }

                else -> {
                    val text = synchronized(lock) { latestText.ifBlank { lastNonEmptyText } }
                    scope.cancel()
                    listener.onFinalText(text)
                }
            }
        }

        private fun triggerHttpFallback(reason: String) {
            val pcmSnapshot: ByteArray
            val tooLarge: Boolean
            val fallbackPartial: String
            val wsToClose: WebSocket?
            synchronized(lock) {
                if (isTerminalLocked() || fallbackAttempted) return
                fallbackAttempted = true
                state = SessionState.FALLBACK_RUNNING
                currentGeneration++
                wsToClose = activeWs
                activeWs = null
                pendingChunks.clear()
                timeoutJob?.cancel()
                timeoutJob = null
                pcmSnapshot = recordedPcm.toByteArray()
                tooLarge = bufferExceededLimit
                fallbackPartial = lastNonEmptyText
            }
            wsToClose?.cancel()

            if (pcmSnapshot.isEmpty()) {
                Timber.w("HTTP fallback skipped (empty PCM); completing with fallbackPartialLen=%d", fallbackPartial.length)
                completeTerminal(fallbackPartial)
                return
            }
            if (tooLarge || pcmSnapshot.size > VoiceProtocol.MAX_AUDIO_BUFFER_BYTES) {
                if (fallbackPartial.isNotBlank()) {
                    Timber.w("HTTP fallback audio exceeded limit; salvaging streamed preview (len=%d)", fallbackPartial.length)
                    completeTerminal(fallbackPartial)
                } else {
                    failTerminal(VoiceError.AudioTooLarge("Recorded audio exceeds 6 MiB limit"))
                }
                return
            }

            Timber.i(
                "Falling back to HTTP /v1/dictate (%d bytes, fallbackPartialLen=%d, reason=%s)",
                pcmSnapshot.size,
                fallbackPartial.length,
                reason,
            )
            scope.launch {
                val permitRes =
                    issuePermit(
                        baseUrl = baseUrl,
                        apiToken = trimmedToken,
                        mode = "http",
                        enableRefine = config.enableRefine,
                        language = config.language,
                        onCallCreated = { call ->
                            synchronized(lock) {
                                if (isTerminalLocked()) {
                                    call.cancel()
                                } else {
                                    activeCall = call
                                }
                            }
                        },
                    )
                synchronized(lock) {
                    activeCall = null
                    if (isTerminalLocked()) return@launch
                }

                val httpPermit =
                    permitRes.getOrElse { err ->
                        if (err is CancellationException) return@launch
                        if (fallbackPartial.isNotBlank()) {
                            Timber.w("HTTP fallback permit failed; salvaging streamed preview (len=%d)", fallbackPartial.length)
                            completeTerminal(fallbackPartial)
                        } else if (err is PermitHttpException && (err.code == 401 || err.code == 403)) {
                            failTerminal(VoiceError.AuthFailed(err.code, err.message))
                        } else {
                            failTerminal(VoiceError.NetworkError(err.message ?: err.javaClass.simpleName))
                        }
                        return@launch
                    }

                val dictateRes =
                    dictateHttp(
                        baseUrl = baseUrl,
                        httpPermit = httpPermit.permit,
                        pcmBytes = pcmSnapshot,
                        onCallCreated = { call ->
                            synchronized(lock) {
                                if (isTerminalLocked()) {
                                    call.cancel()
                                } else {
                                    activeCall = call
                                }
                            }
                        },
                    )
                synchronized(lock) {
                    activeCall = null
                    if (isTerminalLocked()) return@launch
                }

                dictateRes.fold(
                    onSuccess = { resp ->
                        Timber.i(
                            "HTTP /v1/dictate completed (respLen=%d, fallbackLen=%d)",
                            resp.text.length,
                            fallbackPartial.length,
                        )
                        completeTerminal(resp.text)
                    },
                    onFailure = { err ->
                        if (err is CancellationException) return@launch
                        if (fallbackPartial.isNotBlank()) {
                            Timber.w("HTTP /v1/dictate failed; salvaging streamed preview (len=%d)", fallbackPartial.length)
                            completeTerminal(fallbackPartial)
                        } else if (err is PermitHttpException && (err.code == 401 || err.code == 403)) {
                            failTerminal(VoiceError.AuthFailed(err.code, err.message))
                        } else {
                            failTerminal(VoiceError.NetworkError(err.message ?: err.javaClass.simpleName))
                        }
                    },
                )
            }
        }

        private fun completeTerminal(text: String) {
            synchronized(lock) {
                if (isTerminalLocked()) return
                state = SessionState.COMPLETED
                timeoutJob?.cancel()
                timeoutJob = null
            }
            scope.cancel()
            listener.onFinalText(text)
        }

        private fun failTerminal(error: VoiceError) {
            val wsToCancel: WebSocket?
            val callToCancel: Call?
            synchronized(lock) {
                if (isTerminalLocked()) return
                state = SessionState.FAILED
                currentGeneration++
                wsToCancel = activeWs
                activeWs = null
                callToCancel = activeCall
                activeCall = null
                pendingChunks.clear()
                timeoutJob?.cancel()
                timeoutJob = null
            }
            callToCancel?.cancel()
            wsToCancel?.cancel()
            scope.cancel()
            listener.onError(error)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PCM_MEDIA_TYPE = "audio/pcm".toMediaType()

        val shared: VoiceSttClient by lazy { VoiceSttClient() }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient
            .Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
