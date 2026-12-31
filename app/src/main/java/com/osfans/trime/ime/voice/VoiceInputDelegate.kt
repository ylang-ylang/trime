/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.Manifest
import android.content.pm.PackageManager
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.R
import com.osfans.trime.TrimeApplication
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.bar.InputBarDelegate
import com.osfans.trime.ime.broadcast.InputBroadcastReceiver
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.KeyAction
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.util.AppUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import timber.log.Timber

/**
 * Singleton coordinator for voice input supporting two complementary UX modes:
 * 1. **Spacebar press-and-hold (`fromSpaceLongPress = true`)**: displays the Xiaoyi-style
 *    floating [VoiceHoldOverlay] over rows 1–3 while keeping the held Spacebar + top bar visible;
 *    releasing immediately finalizes & commits (or cancels if dragged upward).
 * 2. **Top-bar Mic / Toolbox tap (`fromSpaceLongPress = false`)**: displays the compact 40dp
 *    inline [VoiceBarUi] inside [InputBarDelegate] with hands-free `"tap"` auto-segmentation.
 */
class VoiceInputDelegate(override val di: DI) :
    DIAware,
    InputBroadcastReceiver {
    private val context: ContextThemeWrapper by instance()
    private val service: TrimeInputMethodService by instance()
    private val rime: RimeSession by instance()
    private val windowManager: BoardWindowManager by instance()
    private val inputBar: InputBarDelegate by instance()
    private val holdOverlay: VoiceHoldOverlay by instance()

    private val voicePrefs = AppPrefs.defaultInstance().voice

    private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var uiState: VoiceInlineState = VoiceInlineState.IDLE
    private var noticeMessage: String = ""
    private var noticeAction: VoiceNoticeAction = VoiceNoticeAction.NONE

    private var destroyed = false
    private var startedFromSpaceLongPress = false
    private var usingHoldOverlay = false
    private var holdDragCancelling = false
    private var voiceComposingActive = false
    private var canUpdateEditorComposing = false
    private var fallbackBuffering = false

    private var latestText: String = ""
    private var latestStableLen: Int = 0
    private var elapsedSeconds: Int = 0

    @Volatile
    private var activeSessionToken: Int = 0

    private var timerJob: Job? = null
    private var noticeDismissJob: Job? = null
    private var finalizingBarDelayJob: Job? = null
    private var recorder: VoiceRecorder? = null
    private var sttSession: VoiceSttClient.StreamSession? = null

    val isActive: Boolean
        get() = uiState.isActive

    fun triggerVoiceInput(fromSpaceLongPress: Boolean = false) {
        if (destroyed) return

        // Ensure the main keyboard is visible underneath when triggered from another board window.
        if (!windowManager.isAttached(KeyboardWindow)) {
            windowManager.attachWindow(KeyboardWindow)
        }

        when (VoiceInlineDecision.decideTrigger(uiState)) {
            VoiceInlineDecision.TriggerDecision.STOP_AND_FINALIZE -> {
                stopRecordingAndFinalize()
            }

            VoiceInlineDecision.TriggerDecision.IGNORE -> {
                // Already finalizing; user can tap cancel (×) if they want to abort.
            }

            VoiceInlineDecision.TriggerDecision.START_SESSION -> {
                startOrGuide(fromSpaceLongPress = fromSpaceLongPress)
            }
        }
    }

    fun onSpaceLongPressDragCancelChanged(cancelling: Boolean) {
        if (destroyed || !usingHoldOverlay) return
        if (holdDragCancelling == cancelling) return
        holdDragCancelling = cancelling
        renderHoldOverlay()
    }

    fun onSpaceLongPressReleased(cancelled: Boolean = false) {
        if (destroyed) return
        val effectiveCancelled = cancelled || holdDragCancelling
        when (
            VoiceInlineDecision.decideSpaceLongPressRelease(
                state = uiState,
                startedFromSpaceLongPress = startedFromSpaceLongPress,
                cancelled = effectiveCancelled,
            )
        ) {
            VoiceInlineDecision.HoldReleaseDecision.NONE -> Unit

            VoiceInlineDecision.HoldReleaseDecision.CANCEL -> {
                cancelAndDismiss(clearComposing = true)
            }

            VoiceInlineDecision.HoldReleaseDecision.FINALIZE -> {
                stopRecordingAndFinalize(fromHoldRelease = true)
            }
        }
    }

    fun interceptKeyAction(action: KeyAction): Boolean {
        val isVoiceTrigger = isVoiceTriggerAction(action)
        val isBackspace = action.code == KeyEvent.KEYCODE_DEL
        return applyKeyInterception(isVoiceTrigger = isVoiceTrigger, isBackspace = isBackspace)
    }

    fun interceptKeyCode(code: Int): Boolean {
        val isVoiceTrigger = code == KeyEvent.KEYCODE_VOICE_ASSIST
        val isBackspace = code == KeyEvent.KEYCODE_DEL
        return applyKeyInterception(isVoiceTrigger = isVoiceTrigger, isBackspace = isBackspace)
    }

    fun stopRecordingAndFinalize(fromHoldRelease: Boolean = false) {
        if (destroyed) return
        if (uiState != VoiceInlineState.CONNECTING && uiState != VoiceInlineState.LISTENING) return

        val wasHoldOverlay = usingHoldOverlay
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        holdOverlay.hide()

        val currentRecorder = recorder
        recorder = null
        timerJob?.cancel()
        timerJob = null
        uiState = VoiceInlineState.FINALIZING

        if (fromHoldRelease && wasHoldOverlay) {
            // Avoid top-bar flicker for fast <150ms finalizations; only show finalizing bar if slower.
            scheduleDelayedFinalizingBar(activeSessionToken)
        } else {
            inputBar.showVoiceBar(currentRenderState())
        }

        val session = sttSession
        if (session == null) {
            exitToIdle()
            return
        }

        val tokenId = activeSessionToken
        service.lifecycleScope.launch(Dispatchers.IO) {
            currentRecorder?.stopAndRelease()
            if (!destroyed && tokenId == activeSessionToken) {
                session.finishAudio()
            }
        }
    }

    fun cancelAndDismiss(clearComposing: Boolean = true) {
        if (!uiState.isActive) return
        cancelNoticeAutoDismiss()
        cancelFinalizingBarDelay()
        stopAndResetSession(clearComposing = clearComposing)
        exitToIdle()
    }

    fun dismissNotice() {
        if (uiState != VoiceInlineState.NOTICE) return
        cancelNoticeAutoDismiss()
        exitToIdle()
    }

    fun onNoticeActionClick() {
        if (destroyed || uiState != VoiceInlineState.NOTICE) return
        val action = noticeAction
        cancelNoticeAutoDismiss()
        when (action) {
            VoiceNoticeAction.NONE -> exitToIdle()

            VoiceNoticeAction.OPEN_SETTINGS -> {
                exitToIdle()
                AppUtils.launchMainToVoiceSettings(context)
            }

            VoiceNoticeAction.GRANT_PERMISSION -> {
                if (hasRecordAudioPermission()) {
                    startRecordingSession(fromSpaceLongPress = false)
                } else {
                    exitToIdle()
                    AppUtils.launchVoicePermission(context)
                }
            }

            VoiceNoticeAction.RETRY -> {
                startOrGuide(fromSpaceLongPress = false)
            }
        }
    }

    override fun onWindowAttached(window: BoardWindow) {
        if (window !is KeyboardWindow && isActive) {
            commitInterimIfPresentAndDismiss()
        }
    }

    override fun onStartInput(
        info: EditorInfo,
        restarting: Boolean,
    ) {
        if (!restarting && isActive) {
            cancelAndDismiss(clearComposing = true)
        }
    }

    override fun onFinishInputView() {
        if (isActive) {
            commitInterimIfPresentAndDismiss()
        }
    }

    fun cleanup() {
        if (destroyed) return
        destroyed = true
        cancelNoticeAutoDismiss()
        cancelFinalizingBarDelay()
        holdOverlay.hide()
        stopAndResetSession(clearComposing = true)
        uiState = VoiceInlineState.IDLE
        latestText = ""
        latestStableLen = 0
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        voiceScope.cancel()
    }

    private fun applyKeyInterception(
        isVoiceTrigger: Boolean,
        isBackspace: Boolean,
    ): Boolean = when (
        VoiceInlineDecision.decideKeyInterception(
            state = uiState,
            isVoiceTrigger = isVoiceTrigger,
            isBackspace = isBackspace,
            latestText = latestText,
        )
    ) {
        VoiceInlineDecision.KeyInterceptDecision.PASSTHROUGH -> false

        VoiceInlineDecision.KeyInterceptDecision.DISMISS_NOTICE_AND_PASSTHROUGH -> {
            dismissNotice()
            false
        }

        VoiceInlineDecision.KeyInterceptDecision.CANCEL_AND_CONSUME -> {
            cancelAndDismiss(clearComposing = true)
            true
        }

        VoiceInlineDecision.KeyInterceptDecision.CANCEL_AND_PASSTHROUGH -> {
            cancelAndDismiss(clearComposing = true)
            false
        }

        VoiceInlineDecision.KeyInterceptDecision.COMMIT_AND_PASSTHROUGH -> {
            commitInterimAndDismiss()
            false
        }
    }

    private fun commitInterimIfPresentAndDismiss() {
        if (uiState.isSessionInProgress && latestText.isNotBlank()) {
            commitInterimAndDismiss()
        } else {
            cancelAndDismiss(clearComposing = true)
        }
    }

    private fun commitInterimAndDismiss() {
        val textToCommit = latestText
        cancelNoticeAutoDismiss()
        cancelFinalizingBarDelay()
        voiceComposingActive = false
        if (textToCommit.isNotBlank()) {
            service.commitText(textToCommit)
        }
        stopAndResetSession(clearComposing = false)
        exitToIdle()
    }

    private fun startOrGuide(fromSpaceLongPress: Boolean) {
        cancelNoticeAutoDismiss()
        cancelFinalizingBarDelay()

        if (TrimeApplication.getInstance().isDirectBootMode) {
            showNotice(
                message = context.getString(R.string.voice_direct_boot_locked),
                action = VoiceNoticeAction.NONE,
                autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
            )
            return
        }

        val apiToken = voicePrefs.apiToken.getValue().trim()
        if (apiToken.isEmpty()) {
            showNotice(
                message = context.getString(R.string.voice_token_missing_status),
                action = VoiceNoticeAction.OPEN_SETTINGS,
                autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
            )
            return
        }

        if (!hasRecordAudioPermission()) {
            showNotice(
                message = context.getString(R.string.voice_permission_required_status),
                action = VoiceNoticeAction.GRANT_PERMISSION,
                autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
            )
            AppUtils.launchVoicePermission(context)
            return
        }

        startRecordingSession(fromSpaceLongPress = fromSpaceLongPress)
    }

    private fun startRecordingSession(fromSpaceLongPress: Boolean) {
        if (destroyed) return
        if (!hasRecordAudioPermission()) {
            showNotice(
                message = context.getString(R.string.voice_permission_required_status),
                action = VoiceNoticeAction.GRANT_PERMISSION,
                autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
            )
            AppUtils.launchVoicePermission(context)
            return
        }

        val serverUrl = voicePrefs.serverUrl.getValue()
        val urlValidation = runCatching { VoiceProtocol.normalizeBaseUrl(serverUrl) }
        if (urlValidation.isFailure) {
            stopAndResetSession(clearComposing = true)
            val detail =
                urlValidation.exceptionOrNull()?.message
                    ?: context.getString(R.string.voice_error_unknown)
            showNotice(
                message = context.getString(R.string.voice_error_network, detail),
                action = VoiceNoticeAction.OPEN_SETTINGS,
                autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
            )
            return
        }

        stopAndResetSession(clearComposing = true)
        startedFromSpaceLongPress = fromSpaceLongPress
        usingHoldOverlay = fromSpaceLongPress
        holdDragCancelling = false

        val tokenId = ++activeSessionToken
        latestText = ""
        latestStableLen = 0
        elapsedSeconds = 0
        fallbackBuffering = false
        canUpdateEditorComposing = false

        val apiToken = voicePrefs.apiToken.getValue()
        val mode = VoiceInlineDecision.resolveSessionWireMode(fromSpaceLongPress)
        val enableRefine = voicePrefs.enableRefine.getValue()
        val hotwords = VoiceProtocol.parseHotwords(voicePrefs.hotwords.getValue())

        val config =
            VoiceSttClient.SessionConfig(
                serverUrl = serverUrl,
                apiToken = apiToken,
                mode = mode,
                enableRefine = enableRefine,
                hotwords = hotwords,
            )

        val sessionListener =
            object : VoiceSttClient.SessionListener {
                override fun onReady() {
                    postMain(tokenId) {
                        if (uiState == VoiceInlineState.CONNECTING) {
                            updateStateAndRender(VoiceInlineState.LISTENING)
                        }
                    }
                }

                override fun onPartialText(
                    text: String,
                    stableLen: Int,
                    refined: Boolean,
                ) {
                    postMain(tokenId) {
                        latestText = text
                        latestStableLen = stableLen
                        if (uiState == VoiceInlineState.CONNECTING) {
                            uiState = VoiceInlineState.LISTENING
                        }
                        if (uiState == VoiceInlineState.LISTENING) {
                            renderActiveUi()
                        }
                        if (canUpdateEditorComposing && text.isNotEmpty()) {
                            voiceComposingActive = true
                            service.updateComposingText(text)
                        }
                    }
                }

                override fun onFallbackBuffering() {
                    postMain(tokenId) {
                        fallbackBuffering = true
                        if (uiState == VoiceInlineState.CONNECTING) {
                            uiState = VoiceInlineState.LISTENING
                        }
                        if (uiState == VoiceInlineState.LISTENING) {
                            renderActiveUi()
                        }
                    }
                }

                override fun onFinalizing() {
                    postMain(tokenId) {
                        if (uiState == VoiceInlineState.CONNECTING || uiState == VoiceInlineState.LISTENING) {
                            usingHoldOverlay = false
                            holdOverlay.hide()
                            uiState = VoiceInlineState.FINALIZING
                            inputBar.showVoiceBar(currentRenderState())
                        }
                    }
                }

                override fun onFinalText(text: String) {
                    postMain(tokenId) {
                        handleFinalResult(text)
                    }
                }

                override fun onError(error: VoiceSttClient.VoiceError) {
                    postMain(tokenId) {
                        handleSessionError(error)
                    }
                }
            }

        // Start STT session + AudioRecord in parallel so opening syllables are never clipped.
        val session = VoiceSttClient.shared.startSession(config, sessionListener)
        val newRecorder = VoiceRecorder()
        val startResult =
            newRecorder.start(
                onChunk = { chunk ->
                    session.sendAudioChunk(chunk)
                },
                onAmplitude = { level ->
                    postMain(tokenId) {
                        if (uiState == VoiceInlineState.LISTENING || (usingHoldOverlay && uiState == VoiceInlineState.CONNECTING)) {
                            if (usingHoldOverlay) {
                                holdOverlay.updateAmplitude(level)
                            } else if (uiState == VoiceInlineState.LISTENING) {
                                inputBar.updateVoiceAmplitude(level)
                            }
                        }
                    }
                },
                onError = { err ->
                    Timber.w(err, "VoiceRecorder reported error")
                    postMain(tokenId) {
                        stopAndResetSession(clearComposing = true)
                        showNotice(
                            message = context.getString(R.string.voice_error_recorder, err.message ?: ""),
                            action = VoiceNoticeAction.RETRY,
                            autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                        )
                    }
                },
            )

        if (startResult.isFailure) {
            session.cancel()
            usingHoldOverlay = false
            startedFromSpaceLongPress = false
            val err = startResult.exceptionOrNull()
            Timber.w(err, "Failed to start VoiceRecorder")
            if (err is SecurityException || !hasRecordAudioPermission()) {
                showNotice(
                    message = context.getString(R.string.voice_permission_required_status),
                    action = VoiceNoticeAction.GRANT_PERMISSION,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
                AppUtils.launchVoicePermission(context)
            } else {
                showNotice(
                    message =
                    context.getString(
                        R.string.voice_error_recorder,
                        err?.message ?: context.getString(R.string.voice_error_unknown),
                    ),
                    action = VoiceNoticeAction.RETRY,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
            }
            return
        }

        sttSession = session
        recorder = newRecorder
        if (usingHoldOverlay) {
            uiState = VoiceInlineState.CONNECTING
            inputBar.hideVoiceBar()
            renderHoldOverlay()
        } else {
            holdOverlay.hide()
            enterVoiceBar(VoiceInlineState.CONNECTING)
        }
        startElapsedTimer(tokenId)

        // Flush any uncommitted Rime composition before voice composing writes to InputConnection,
        // preventing async InlinePreeditMessage("") from wiping live voice preview.
        voiceScope.launch {
            if (rime.run { statusCached.isComposing }) {
                val flushJob =
                    service.postRimeJob {
                        if (statusCached.isComposing) {
                            commitComposition()
                        }
                    }
                flushJob.join()
                yield()
            }
            if (destroyed || tokenId != activeSessionToken) return@launch
            canUpdateEditorComposing = true
            if (latestText.isNotEmpty() && uiState.isSessionInProgress) {
                voiceComposingActive = true
                service.updateComposingText(latestText)
            }
        }
    }

    private fun handleFinalResult(finalText: String) {
        cancelFinalizingBarDelay()
        val currentRecorder = recorder
        recorder = null
        releaseRecorderAsync(currentRecorder)
        sttSession = null
        timerJob?.cancel()
        timerJob = null
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        holdOverlay.hide()

        val trimmed = finalText.trim()
        if (trimmed.isNotEmpty()) {
            latestText = ""
            latestStableLen = 0
            voiceComposingActive = false
            service.commitText(trimmed)
            exitToIdle()
        } else {
            clearVoiceComposingIfActive()
            latestText = ""
            latestStableLen = 0
            showNotice(
                message = context.getString(R.string.voice_status_empty),
                action = VoiceNoticeAction.RETRY,
                autoDismissMs = VoiceInlineDecision.EMPTY_NOTICE_DISMISS_MS,
            )
        }
    }

    private fun handleSessionError(error: VoiceSttClient.VoiceError) {
        cancelFinalizingBarDelay()
        val currentRecorder = recorder
        recorder = null
        releaseRecorderAsync(currentRecorder)
        sttSession = null
        timerJob?.cancel()
        timerJob = null
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        holdOverlay.hide()
        clearVoiceComposingIfActive()
        latestText = ""
        latestStableLen = 0

        when (error) {
            is VoiceSttClient.VoiceError.InvalidConfig -> {
                if (voicePrefs.apiToken.getValue().isBlank()) {
                    showNotice(
                        message = context.getString(R.string.voice_token_missing_status),
                        action = VoiceNoticeAction.OPEN_SETTINGS,
                        autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                    )
                } else {
                    val detail =
                        error.detail?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.voice_error_unknown)
                    showNotice(
                        message = context.getString(R.string.voice_error_network, detail),
                        action = VoiceNoticeAction.OPEN_SETTINGS,
                        autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                    )
                }
            }

            is VoiceSttClient.VoiceError.AuthFailed -> {
                showNotice(
                    message = context.getString(R.string.voice_error_auth_failed, error.httpCode),
                    action = VoiceNoticeAction.OPEN_SETTINGS,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
            }

            is VoiceSttClient.VoiceError.Timeout -> {
                showNotice(
                    message = context.getString(R.string.voice_error_timeout),
                    action = VoiceNoticeAction.RETRY,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
            }

            is VoiceSttClient.VoiceError.AudioTooLarge -> {
                showNotice(
                    message = context.getString(R.string.voice_error_audio_too_large),
                    action = VoiceNoticeAction.RETRY,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
            }

            is VoiceSttClient.VoiceError.ServerError -> {
                val detail = error.detail?.takeIf { it.isNotBlank() } ?: error.code
                showNotice(
                    message = context.getString(R.string.voice_error_server, detail),
                    action = VoiceNoticeAction.RETRY,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
            }

            is VoiceSttClient.VoiceError.NetworkError -> {
                val detail =
                    error.detail?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.voice_error_network_generic)
                showNotice(
                    message = context.getString(R.string.voice_error_network, detail),
                    action = VoiceNoticeAction.RETRY,
                    autoDismissMs = VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS,
                )
            }
        }
    }

    private fun stopAndResetSession(clearComposing: Boolean) {
        activeSessionToken++
        timerJob?.cancel()
        timerJob = null
        val currentRecorder = recorder
        recorder = null
        val currentSession = sttSession
        sttSession = null
        currentSession?.cancel()
        releaseRecorderAsync(currentRecorder)
        canUpdateEditorComposing = false
        fallbackBuffering = false
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        holdOverlay.hide()
        latestText = ""
        latestStableLen = 0
        if (clearComposing) {
            clearVoiceComposingIfActive()
        }
    }

    private fun releaseRecorderAsync(target: VoiceRecorder?) {
        if (target == null) return
        service.lifecycleScope.launch(Dispatchers.IO) {
            target.stopAndRelease()
        }
    }

    private fun clearVoiceComposingIfActive() {
        if (voiceComposingActive) {
            voiceComposingActive = false
            service.updateComposingText("")
        }
    }

    private fun startElapsedTimer(tokenId: Int) {
        timerJob?.cancel()
        timerJob =
            voiceScope.launch {
                while (
                    isActive &&
                    !destroyed &&
                    tokenId == activeSessionToken &&
                    (uiState == VoiceInlineState.CONNECTING || uiState == VoiceInlineState.LISTENING)
                ) {
                    delay(1_000L)
                    if (destroyed || tokenId != activeSessionToken) break
                    if (uiState != VoiceInlineState.CONNECTING && uiState != VoiceInlineState.LISTENING) break
                    elapsedSeconds++
                    if (uiState == VoiceInlineState.LISTENING || usingHoldOverlay) {
                        renderActiveUi()
                    }
                }
            }
    }

    private fun scheduleDelayedFinalizingBar(tokenId: Int) {
        cancelFinalizingBarDelay()
        finalizingBarDelayJob =
            voiceScope.launch {
                delay(VoiceInlineDecision.HOLD_FINALIZING_BAR_DELAY_MS)
                if (!destroyed && tokenId == activeSessionToken && uiState == VoiceInlineState.FINALIZING) {
                    inputBar.showVoiceBar(currentRenderState())
                }
            }
    }

    private fun cancelFinalizingBarDelay() {
        finalizingBarDelayJob?.cancel()
        finalizingBarDelayJob = null
    }

    private fun showNotice(
        message: String,
        action: VoiceNoticeAction,
        autoDismissMs: Long,
    ) {
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        holdOverlay.hide()
        noticeMessage = message
        noticeAction = action
        enterVoiceBar(VoiceInlineState.NOTICE)
        scheduleNoticeAutoDismiss(autoDismissMs)
    }

    private fun scheduleNoticeAutoDismiss(delayMs: Long) {
        cancelNoticeAutoDismiss()
        noticeDismissJob =
            voiceScope.launch {
                delay(delayMs)
                if (!destroyed && uiState == VoiceInlineState.NOTICE) {
                    exitToIdle()
                }
            }
    }

    private fun cancelNoticeAutoDismiss() {
        noticeDismissJob?.cancel()
        noticeDismissJob = null
    }

    private fun enterVoiceBar(newState: VoiceInlineState) {
        uiState = newState
        inputBar.showVoiceBar(currentRenderState())
    }

    private fun updateStateAndRender(newState: VoiceInlineState) {
        uiState = newState
        renderActiveUi()
    }

    private fun renderActiveUi() {
        if (usingHoldOverlay) {
            renderHoldOverlay()
        } else {
            inputBar.updateVoiceBar(currentRenderState())
        }
    }

    private fun renderHoldOverlay() {
        holdOverlay.render(
            VoiceHoldOverlay.RenderState(
                visible = usingHoldOverlay && uiState.isSessionInProgress,
                mode = uiState,
                elapsedSeconds = elapsedSeconds,
                latestText = latestText,
                cancelling = holdDragCancelling,
            ),
        )
    }

    private fun exitToIdle() {
        cancelFinalizingBarDelay()
        uiState = VoiceInlineState.IDLE
        noticeMessage = ""
        noticeAction = VoiceNoticeAction.NONE
        startedFromSpaceLongPress = false
        usingHoldOverlay = false
        holdDragCancelling = false
        latestText = ""
        latestStableLen = 0
        holdOverlay.hide()
        inputBar.hideVoiceBar()
    }

    private fun currentRenderState(): VoiceBarUi.RenderState = VoiceBarUi.RenderState(
        mode = uiState,
        elapsedSeconds = elapsedSeconds,
        latestText = latestText,
        latestStableLen = latestStableLen,
        fallbackBuffering = fallbackBuffering,
        noticeMessage = noticeMessage,
        noticeAction = noticeAction,
    )

    private fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private fun postMain(
        tokenId: Int,
        block: () -> Unit,
    ) {
        ContextCompat.getMainExecutor(context).execute {
            if (destroyed || tokenId != activeSessionToken) return@execute
            block()
        }
    }

    companion object {
        fun isVoiceTriggerAction(action: KeyAction): Boolean = (action.code == KeyEvent.KEYCODE_FUNCTION && action.command == "voice_input") ||
            action.code == KeyEvent.KEYCODE_VOICE_ASSIST
    }
}
