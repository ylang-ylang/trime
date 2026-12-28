/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.R
import com.osfans.trime.TrimeApplication
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.bar.ui.ToolButton
import com.osfans.trime.ime.broadcast.InputBroadcastReceiver
import com.osfans.trime.ime.core.TrimeInputMethodService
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
import org.kodein.di.instance
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.imageResource
import splitties.views.padding
import splitties.views.verticalPadding
import timber.log.Timber
import java.util.Locale

/**
 * Built-in streaming voice input board window backed by `raft-stt-sidecar`.
 */
class VoiceInputWindow(di: DI) :
    BoardWindow.BarBoardWindow(di),
    InputBroadcastReceiver {
    private val service: TrimeInputMethodService by instance()
    private val rime: RimeSession by instance()
    private val windowManager: BoardWindowManager by instance()
    private val scope: ThemeScope by instance()
    private val theme: Theme get() = scope.theme
    private val voicePrefs = AppPrefs.defaultInstance().voice

    override val showTitle: Boolean = true

    override val title: String
        get() = context.getString(R.string.voice_input)

    private enum class UiState {
        IDLE,
        LISTENING,
        FINALIZING,
        ERROR,
        NEEDS_TOKEN,
        NEEDS_PERMISSION,
        DIRECT_BOOT_LOCKED,
    }

    private var uiState: UiState = UiState.IDLE
    private var attached = false
    private var viewCreated = false
    private var voiceComposingActive = false
    private var canUpdateEditorComposing = false
    private var fallbackBuffering = false
    private var permissionRequestedOnce = false

    private var latestText: String = ""
    private var latestStableLen: Int = 0
    private var elapsedSeconds: Int = 0

    @Volatile
    private var activeSessionToken: Int = 0

    private var windowScope: CoroutineScope? = null
    private var timerJob: Job? = null
    private var recorder: VoiceRecorder? = null
    private var sttSession: VoiceSttClient.StreamSession? = null

    private val settingsButton by lazy {
        ToolButton(context, R.drawable.ic_baseline_settings_24, scope).apply {
            contentDescription = context.getString(R.string.voice_open_settings)
            setOnClickListener {
                stopAndResetSession(clearComposing = true)
                AppUtils.launchMainToVoiceSettings(context)
            }
        }
    }

    private val barExternalView by lazy {
        context.constraintLayout {
            val size = dp(theme.style.run { candidateViewHeight + commentHeight })
            add(
                settingsButton,
                lParams(size, size) {
                    endOfParent()
                },
            )
        }
    }

    private lateinit var previewCard: View
    private lateinit var previewScrollView: ScrollView
    private lateinit var previewTextView: TextView
    private lateinit var actionHintButton: TextView
    private lateinit var statusTextView: TextView
    private lateinit var cancelButton: ImageView
    private lateinit var micHaloView: View
    private lateinit var micButton: ImageView
    private lateinit var rightActionButton: ImageView

    private val rootView by lazy { buildRootView() }

    override fun onCreateBarView(): View = barExternalView

    override fun onCreateView(): View {
        val view = rootView
        viewCreated = true
        applyThemeColors()
        return view
    }

    override fun onAttached() {
        attached = true
        windowScope?.cancel()
        windowScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        permissionRequestedOnce = false
        startOrGuide()
    }

    override fun onDetached() {
        attached = false
        stopAndResetSession(clearComposing = true)
        windowScope?.cancel()
        windowScope = null
    }

    override fun onFinishInputView() {
        if (!attached) return
        stopAndResetSession(clearComposing = true)
        if (windowManager.isAttached(this)) {
            windowManager.attachWindow(KeyboardWindow)
        }
    }

    override fun refreshColors() {
        if (!viewCreated) return
        settingsButton.refreshColors()
        applyThemeColors()
        renderPreviewText()
        renderControls()
    }

    private fun buildRootView(): View = context.constraintLayout {
        horizontalPadding = dp(12)
        verticalPadding = dp(8)

        previewTextView =
            textView {
                textSize = 16f
                setLineSpacing(dp(2).toFloat(), 1f)
                gravity = Gravity.START or Gravity.TOP
            }

        previewScrollView =
            view(::ScrollView) {
                isVerticalScrollBarEnabled = true
                add(previewTextView, lParams(matchParent, wrapContent))
            }

        actionHintButton =
            textView {
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                gravity = gravityCenter
                horizontalPadding = dp(14)
                verticalPadding = dp(6)
                isVisible = false
            }

        previewCard =
            constraintLayout {
                horizontalPadding = dp(12)
                verticalPadding = dp(8)

                add(
                    previewScrollView,
                    lParams(matchConstraints, matchConstraints) {
                        topOfParent()
                        startOfParent()
                        endOfParent()
                        above(actionHintButton, dp(4))
                    },
                )
                add(
                    actionHintButton,
                    lParams(wrapContent, wrapContent) {
                        bottomOfParent()
                        centerHorizontally()
                    },
                )
            }

        statusTextView =
            textView {
                textSize = 12.5f
                isSingleLine = true
                gravity = gravityCenter
            }

        cancelButton =
            imageView {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                padding = dp(10)
                imageResource = R.drawable.ic_baseline_close_24
                contentDescription = context.getString(R.string.cancel)
                setOnClickListener {
                    stopAndResetSession(clearComposing = true)
                    windowManager.attachWindow(KeyboardWindow)
                }
            }

        micHaloView = view(::View) {
            alpha = 0f
        }

        micButton =
            imageView {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                padding = dp(14)
                imageResource = R.drawable.ic_baseline_mic_24
                contentDescription = context.getString(R.string.voice_input)
                setOnClickListener { onPrimaryButtonClick() }
            }

        val micContainer =
            frameLayout {
                clipChildren = false
                clipToPadding = false
                add(
                    micHaloView,
                    lParams(dp(56), dp(56)) {
                        gravity = gravityCenter
                    },
                )
                add(
                    micButton,
                    lParams(dp(56), dp(56)) {
                        gravity = gravityCenter
                    },
                )
            }

        rightActionButton =
            imageView {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                padding = dp(10)
                imageResource = R.drawable.ic_baseline_backspace_24
                contentDescription = context.getString(R.string.voice_backspace)
                setOnClickListener { onRightActionClick() }
            }

        val controlsRow =
            constraintLayout {
                clipChildren = false
                clipToPadding = false
                add(
                    cancelButton,
                    lParams(dp(44), dp(44)) {
                        startOfParent(dp(12))
                        centerVertically()
                    },
                )
                add(
                    micContainer,
                    lParams(dp(72), dp(72)) {
                        centerVertically()
                        startToEndOf(cancelButton)
                        endToStartOf(rightActionButton)
                    },
                )
                add(
                    rightActionButton,
                    lParams(dp(44), dp(44)) {
                        endOfParent(dp(12))
                        centerVertically()
                    },
                )
            }

        add(
            previewCard,
            lParams(matchConstraints, matchConstraints) {
                topOfParent()
                startOfParent()
                endOfParent()
                above(statusTextView, dp(6))
            },
        )
        add(
            statusTextView,
            lParams(matchConstraints, wrapContent) {
                startOfParent()
                endOfParent()
                above(controlsRow, dp(4))
            },
        )
        add(
            controlsRow,
            lParams(matchConstraints, dp(72)) {
                startOfParent()
                endOfParent()
                bottomOfParent()
            },
        )
    }

    private fun startOrGuide() {
        if (TrimeApplication.getInstance().isDirectBootMode) {
            setUiState(UiState.DIRECT_BOOT_LOCKED, context.getString(R.string.voice_direct_boot_locked))
            return
        }

        val apiToken = voicePrefs.apiToken.getValue().trim()
        if (apiToken.isEmpty()) {
            setUiState(UiState.NEEDS_TOKEN, context.getString(R.string.voice_token_missing_status))
            return
        }

        if (!hasRecordAudioPermission()) {
            setUiState(UiState.NEEDS_PERMISSION, context.getString(R.string.voice_permission_required_status))
            if (!permissionRequestedOnce) {
                permissionRequestedOnce = true
                AppUtils.launchVoicePermission(context)
            }
            return
        }

        startRecordingSession()
    }

    private fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private fun onPrimaryButtonClick() {
        when (uiState) {
            UiState.DIRECT_BOOT_LOCKED -> {
                setUiState(UiState.DIRECT_BOOT_LOCKED, context.getString(R.string.voice_direct_boot_locked))
            }

            UiState.NEEDS_TOKEN -> {
                stopAndResetSession(clearComposing = true)
                AppUtils.launchMainToVoiceSettings(context)
            }

            UiState.NEEDS_PERMISSION -> {
                if (hasRecordAudioPermission()) {
                    startRecordingSession()
                } else {
                    AppUtils.launchVoicePermission(context)
                }
            }

            UiState.LISTENING -> {
                stopRecordingAndFinalize()
            }

            UiState.FINALIZING -> {
                // Already waiting for final transcription/refinement; ignore extra taps.
            }

            UiState.IDLE,
            UiState.ERROR,
            -> {
                startOrGuide()
            }
        }
    }

    private fun onRightActionClick() {
        when (uiState) {
            UiState.LISTENING -> {
                // Discard current utterance and start fresh immediately without leaving voice mode.
                stopAndResetSession(clearComposing = true)
                startOrGuide()
            }

            UiState.FINALIZING -> Unit

            else -> {
                service.sendDownUpKeyEvent(KeyEvent.KEYCODE_DEL)
            }
        }
    }

    private fun startRecordingSession() {
        if (!attached) return
        if (!hasRecordAudioPermission()) {
            setUiState(UiState.NEEDS_PERMISSION, context.getString(R.string.voice_permission_required_status))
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
            setUiState(UiState.ERROR, context.getString(R.string.voice_error_network, detail))
            return
        }

        stopAndResetSession(clearComposing = true)

        val tokenId = ++activeSessionToken
        latestText = ""
        latestStableLen = 0
        elapsedSeconds = 0
        fallbackBuffering = false
        canUpdateEditorComposing = false

        val apiToken = voicePrefs.apiToken.getValue()
        val mode = voicePrefs.mode.getValue().wireValue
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
                override fun onPartialText(
                    text: String,
                    stableLen: Int,
                    refined: Boolean,
                ) {
                    postMain(tokenId) {
                        latestText = text
                        latestStableLen = stableLen
                        renderPreviewText()
                        if (canUpdateEditorComposing && text.isNotEmpty()) {
                            voiceComposingActive = true
                            service.updateComposingText(text)
                        }
                    }
                }

                override fun onFallbackBuffering() {
                    postMain(tokenId) {
                        fallbackBuffering = true
                        if (uiState == UiState.LISTENING) {
                            updateListeningStatus()
                        }
                    }
                }

                override fun onFinalizing() {
                    postMain(tokenId) {
                        if (uiState == UiState.LISTENING) {
                            setUiState(UiState.FINALIZING, context.getString(R.string.voice_status_finalizing))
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

        // Start STT session + AudioRecord immediately so the opening syllable is never clipped.
        val session = VoiceSttClient.shared.startSession(config, sessionListener)
        val newRecorder = VoiceRecorder()
        val startResult =
            newRecorder.start(
                onChunk = { chunk ->
                    session.sendAudioChunk(chunk)
                },
                onAmplitude = { level ->
                    postMain(tokenId) {
                        if (uiState == UiState.LISTENING) {
                            updateMicAmplitude(level)
                        }
                    }
                },
                onError = { err ->
                    Timber.w(err, "VoiceRecorder reported error")
                    postMain(tokenId) {
                        stopAndResetSession(clearComposing = true)
                        setUiState(
                            UiState.ERROR,
                            context.getString(R.string.voice_error_recorder, err.message ?: ""),
                        )
                    }
                },
            )

        if (startResult.isFailure) {
            session.cancel()
            val err = startResult.exceptionOrNull()
            Timber.w(err, "Failed to start VoiceRecorder")
            if (err is SecurityException || !hasRecordAudioPermission()) {
                setUiState(UiState.NEEDS_PERMISSION, context.getString(R.string.voice_permission_required_status))
                AppUtils.launchVoicePermission(context)
            } else {
                setUiState(
                    UiState.ERROR,
                    context.getString(
                        R.string.voice_error_recorder,
                        err?.message ?: context.getString(R.string.voice_error_unknown),
                    ),
                )
            }
            return
        }

        sttSession = session
        recorder = newRecorder
        setUiState(UiState.LISTENING, formatListeningStatus())
        startElapsedTimer(tokenId)

        // Flush any uncommitted Rime composition before voice composing writes to InputConnection,
        // preventing async InlinePreeditMessage("") from wiping live voice preview.
        windowScope?.launch {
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
            if (!attached || tokenId != activeSessionToken) return@launch
            canUpdateEditorComposing = true
            if (latestText.isNotEmpty() && (uiState == UiState.LISTENING || uiState == UiState.FINALIZING)) {
                voiceComposingActive = true
                service.updateComposingText(latestText)
            }
        }
    }

    private fun stopRecordingAndFinalize() {
        val currentRecorder = recorder
        recorder = null
        timerJob?.cancel()
        timerJob = null
        resetMicHalo()
        setUiState(UiState.FINALIZING, context.getString(R.string.voice_status_finalizing))

        val session = sttSession
        if (session == null) {
            setUiState(UiState.IDLE, context.getString(R.string.voice_status_idle))
            return
        }

        // Stop AudioRecord on a worker coroutine to flush the trailing PCM chunk before sending `stop`.
        val tokenId = activeSessionToken
        service.lifecycleScope.launch(Dispatchers.IO) {
            currentRecorder?.stopAndRelease()
            if (tokenId == activeSessionToken) {
                session.finishAudio()
            }
        }
    }

    private fun handleFinalResult(finalText: String) {
        val currentRecorder = recorder
        recorder = null
        releaseRecorderAsync(currentRecorder)
        sttSession = null
        timerJob?.cancel()
        timerJob = null
        resetMicHalo()

        val trimmed = finalText.trim()
        if (trimmed.isNotEmpty()) {
            latestText = trimmed
            latestStableLen = trimmed.length
            voiceComposingActive = false
            service.commitText(trimmed)
            if (attached && windowManager.isAttached(this)) {
                windowManager.attachWindow(KeyboardWindow)
            }
        } else {
            clearVoiceComposingIfActive()
            latestText = ""
            latestStableLen = 0
            setUiState(UiState.IDLE, context.getString(R.string.voice_status_empty))
        }
    }

    private fun handleSessionError(error: VoiceSttClient.VoiceError) {
        val currentRecorder = recorder
        recorder = null
        releaseRecorderAsync(currentRecorder)
        sttSession = null
        timerJob?.cancel()
        timerJob = null
        resetMicHalo()
        clearVoiceComposingIfActive()

        val message =
            when (error) {
                is VoiceSttClient.VoiceError.InvalidConfig -> {
                    if (voicePrefs.apiToken.getValue().isBlank()) {
                        setUiState(UiState.NEEDS_TOKEN, context.getString(R.string.voice_token_missing_status))
                        return
                    }
                    context.getString(
                        R.string.voice_error_network,
                        error.detail?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.voice_error_unknown),
                    )
                }

                is VoiceSttClient.VoiceError.AuthFailed ->
                    context.getString(R.string.voice_error_auth_failed, error.httpCode)

                is VoiceSttClient.VoiceError.Timeout ->
                    context.getString(R.string.voice_error_timeout)

                is VoiceSttClient.VoiceError.AudioTooLarge ->
                    context.getString(R.string.voice_error_audio_too_large)

                is VoiceSttClient.VoiceError.ServerError ->
                    context.getString(
                        R.string.voice_error_server,
                        error.detail?.takeIf { it.isNotBlank() } ?: error.code,
                    )

                is VoiceSttClient.VoiceError.NetworkError ->
                    context.getString(
                        R.string.voice_error_network,
                        error.detail?.takeIf { it.isNotBlank() }
                            ?: context.getString(R.string.voice_error_network_generic),
                    )
            }
        setUiState(UiState.ERROR, message)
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
        if (clearComposing) {
            clearVoiceComposingIfActive()
        }
        if (viewCreated) {
            resetMicHalo()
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
            windowScope?.launch {
                while (isActive && attached && tokenId == activeSessionToken && uiState == UiState.LISTENING) {
                    delay(1000L)
                    if (!attached || tokenId != activeSessionToken || uiState != UiState.LISTENING) break
                    elapsedSeconds++
                    updateListeningStatus()
                }
            }
    }

    private fun formatListeningStatus(): String {
        val mm = elapsedSeconds / 60
        val ss = elapsedSeconds % 60
        val duration = String.format(Locale.US, "%02d:%02d", mm, ss)
        return if (fallbackBuffering) {
            context.getString(R.string.voice_status_buffering_timer, duration)
        } else {
            context.getString(R.string.voice_status_listening_timer, duration)
        }
    }

    private fun updateListeningStatus() {
        if (!viewCreated) return
        statusTextView.text = formatListeningStatus()
    }

    private fun setUiState(
        newState: UiState,
        statusMessage: String,
    ) {
        uiState = newState
        if (!viewCreated) return
        statusTextView.text = statusMessage
        renderPreviewText()
        renderControls()
    }

    private fun renderPreviewText() {
        if (!viewCreated) return
        val primaryColor = resolvePrimaryTextColor()
        val secondaryColor = resolveSecondaryTextColor(primaryColor)

        when (uiState) {
            UiState.DIRECT_BOOT_LOCKED -> {
                previewTextView.setTextColor(secondaryColor)
                previewTextView.text = context.getString(R.string.voice_direct_boot_locked)
                actionHintButton.isVisible = false
            }

            UiState.NEEDS_TOKEN -> {
                previewTextView.setTextColor(secondaryColor)
                previewTextView.text = context.getString(R.string.voice_token_missing_guide)
                actionHintButton.text = context.getString(R.string.voice_go_to_settings)
                actionHintButton.isVisible = true
                actionHintButton.setOnClickListener {
                    stopAndResetSession(clearComposing = true)
                    AppUtils.launchMainToVoiceSettings(context)
                }
            }

            UiState.NEEDS_PERMISSION -> {
                previewTextView.setTextColor(secondaryColor)
                previewTextView.text = context.getString(R.string.voice_permission_required_guide)
                actionHintButton.text = context.getString(R.string.voice_grant_permission_action)
                actionHintButton.isVisible = true
                actionHintButton.setOnClickListener {
                    if (hasRecordAudioPermission()) {
                        startRecordingSession()
                    } else {
                        AppUtils.launchVoicePermission(context)
                    }
                }
            }

            UiState.LISTENING,
            UiState.FINALIZING,
            UiState.IDLE,
            UiState.ERROR,
            -> {
                actionHintButton.isVisible = false
                if (latestText.isEmpty()) {
                    previewTextView.setTextColor(secondaryColor)
                    previewTextView.text =
                        when (uiState) {
                            UiState.LISTENING -> context.getString(R.string.voice_listening_hint)
                            UiState.FINALIZING -> context.getString(R.string.voice_status_finalizing)
                            UiState.ERROR -> context.getString(R.string.voice_error_retry_hint)
                            else -> context.getString(R.string.voice_idle_hint)
                        }
                } else {
                    val split = VoiceProtocol.splitTextByStableLen(latestText, latestStableLen)
                    val ssb = SpannableStringBuilder()
                    if (split.stable.isNotEmpty()) {
                        val start = ssb.length
                        ssb.append(split.stable)
                        ssb.setSpan(
                            ForegroundColorSpan(primaryColor),
                            start,
                            ssb.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                    if (split.partial.isNotEmpty()) {
                        val start = ssb.length
                        ssb.append(split.partial)
                        ssb.setSpan(
                            ForegroundColorSpan(secondaryColor),
                            start,
                            ssb.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                    previewTextView.text = ssb
                    previewScrollView.post {
                        previewScrollView.fullScroll(View.FOCUS_DOWN)
                    }
                }
            }
        }
    }

    private fun renderControls() {
        if (!viewCreated) return
        val accentColor = resolveAccentColor()
        val accentTextColor = resolveAccentTextColor()
        val primaryTextColor = resolvePrimaryTextColor()

        when (uiState) {
            UiState.LISTENING -> {
                micButton.isEnabled = true
                micButton.alpha = 1f
                micButton.imageResource = R.drawable.ic_baseline_stop_24
                micButton.imageTintList = ColorStateList.valueOf(Color.WHITE)
                micButton.background = circleDrawable(RECORDING_RED)
                micHaloView.background = circleDrawable(RECORDING_RED)
                micButton.contentDescription = context.getString(R.string.voice_stop_and_commit)

                rightActionButton.isEnabled = true
                rightActionButton.alpha = 1f
                rightActionButton.imageResource = R.drawable.ic_baseline_refresh_reversed_24
                rightActionButton.contentDescription = context.getString(R.string.voice_restart_recording)
            }

            UiState.FINALIZING -> {
                micButton.isEnabled = false
                micButton.alpha = 0.65f
                micButton.imageResource = R.drawable.ic_baseline_mic_24
                micButton.imageTintList = ColorStateList.valueOf(accentTextColor)
                micButton.background = circleDrawable(accentColor)
                micButton.contentDescription = context.getString(R.string.voice_status_finalizing)

                rightActionButton.isEnabled = false
                rightActionButton.alpha = 0.4f
                rightActionButton.imageResource = R.drawable.ic_baseline_backspace_24
            }

            UiState.DIRECT_BOOT_LOCKED -> {
                micButton.isEnabled = false
                micButton.alpha = 0.4f
                micButton.imageResource = R.drawable.ic_baseline_mic_24
                micButton.imageTintList = ColorStateList.valueOf(primaryTextColor)
                micButton.background = circleDrawable(ColorUtils.setAlphaComponent(primaryTextColor, 40))

                rightActionButton.isEnabled = false
                rightActionButton.alpha = 0.4f
                rightActionButton.imageResource = R.drawable.ic_baseline_backspace_24
            }

            else -> {
                micButton.isEnabled = true
                micButton.alpha = 1f
                micButton.imageResource = R.drawable.ic_baseline_mic_24
                micButton.imageTintList = ColorStateList.valueOf(accentTextColor)
                micButton.background = circleDrawable(accentColor)
                micHaloView.background = circleDrawable(accentColor)
                micButton.contentDescription = context.getString(R.string.voice_start_recording)

                rightActionButton.isEnabled = true
                rightActionButton.alpha = 1f
                rightActionButton.imageResource = R.drawable.ic_baseline_backspace_24
                rightActionButton.contentDescription = context.getString(R.string.voice_backspace)
            }
        }
    }

    private fun updateMicAmplitude(level: Float) {
        if (!viewCreated) return
        val clamped = level.coerceIn(0f, 1f)
        val scale = 1.0f + clamped * 0.34f
        micHaloView.scaleX = scale
        micHaloView.scaleY = scale
        micHaloView.alpha = 0.16f + clamped * 0.34f
    }

    private fun resetMicHalo() {
        if (!viewCreated) return
        micHaloView.scaleX = 1f
        micHaloView.scaleY = 1f
        micHaloView.alpha = 0f
    }

    private fun applyThemeColors() {
        val primaryTextColor = resolvePrimaryTextColor()
        val secondaryTextColor = resolveSecondaryTextColor(primaryTextColor)
        val accentColor = resolveAccentColor()
        val accentTextColor = resolveAccentTextColor()

        previewCard.background =
            scope.decorDrawable(
                "key_back_color",
                "key_border_color",
                context.dp(theme.style.keyBorder),
                context.dp(theme.style.roundCorner.coerceAtLeast(8f)),
            )

        statusTextView.setTextColor(secondaryTextColor)

        val secondaryButtonBg =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(primaryTextColor, 26))
            }
        cancelButton.background = secondaryButtonBg
        cancelButton.imageTintList = ColorStateList.valueOf(primaryTextColor)

        rightActionButton.background =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(primaryTextColor, 26))
            }
        rightActionButton.imageTintList = ColorStateList.valueOf(primaryTextColor)

        actionHintButton.setTextColor(accentTextColor)
        actionHintButton.background =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(16).toFloat()
                setColor(accentColor)
            }
    }

    @ColorInt
    private fun resolvePrimaryTextColor(): Int = runCatching { scope.colors.keyTextColor }.getOrDefault(Color.DKGRAY)

    @ColorInt
    private fun resolveSecondaryTextColor(@ColorInt fallbackPrimary: Int): Int = runCatching { scope.colors.keySymbolColor }
        .getOrElse { ColorUtils.setAlphaComponent(fallbackPrimary, 160) }

    @ColorInt
    private fun resolveAccentColor(): Int = runCatching { scope.colors.hilitedCandidateBackColor }
        .getOrNull()
        ?.takeIf { Color.alpha(it) > 0 }
        ?: DEFAULT_ACCENT_BLUE

    @ColorInt
    private fun resolveAccentTextColor(): Int = runCatching { scope.colors.hilitedCandidateTextColor }.getOrDefault(Color.WHITE)

    private fun circleDrawable(@ColorInt color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun postMain(
        tokenId: Int,
        block: () -> Unit,
    ) {
        val mainExecutor = ContextCompat.getMainExecutor(context)
        mainExecutor.execute {
            if (!attached || tokenId != activeSessionToken) return@execute
            block()
        }
    }

    companion object {
        private const val RECORDING_RED = 0xFFE53935.toInt()
        private const val DEFAULT_ACCENT_BLUE = 0xFF3266A0.toInt()
    }
}
