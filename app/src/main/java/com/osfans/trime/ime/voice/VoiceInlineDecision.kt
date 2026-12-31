/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.voicebridge.core.VoiceTriggerMode
import java.util.Locale

/**
 * Pure Kotlin state and decision rules for voice input (both top-bar inline mode
 * and Spacebar press-and-hold floating card mode).
 *
 * Intentionally free of Android framework dependencies so every transition,
 * key-interception rule, spacebar hold-release/drag-cancel rule, and timer
 * formatting rule is covered by fast JVM unit tests.
 */
enum class VoiceInlineState {
    IDLE,
    CONNECTING,
    LISTENING,
    FINALIZING,
    NOTICE,
    ;

    val isActive: Boolean
        get() = this != IDLE

    val isSessionInProgress: Boolean
        get() = this == CONNECTING || this == LISTENING || this == FINALIZING
}

enum class VoiceNoticeAction {
    NONE,
    OPEN_SETTINGS,
    GRANT_PERMISSION,
    RETRY,
}

object VoiceInlineDecision {
    const val EMPTY_NOTICE_DISMISS_MS = 2_500L
    const val ERROR_NOTICE_DISMISS_MS = 4_500L
    const val HOLD_FINALIZING_BAR_DELAY_MS = 150L
    const val HOLD_CANCEL_DRAG_THRESHOLD_DP = 48

    enum class TriggerDecision {
        START_SESSION,
        STOP_AND_FINALIZE,
        IGNORE,
    }

    enum class HoldReleaseDecision {
        NONE,
        FINALIZE,
        CANCEL,
    }

    enum class KeyInterceptDecision {
        PASSTHROUGH,
        DISMISS_NOTICE_AND_PASSTHROUGH,
        CANCEL_AND_CONSUME,
        CANCEL_AND_PASSTHROUGH,
        COMMIT_AND_PASSTHROUGH,
    }

    /**
     * Spacebar long-press always uses [VoiceTriggerMode.HOLD] so the server never auto-segments
     * early while the user's thumb is down. Tapping the toolbar Mic or Toolbox entry uses [VoiceTriggerMode.TAP].
     */
    fun resolveTriggerMode(fromSpaceLongPress: Boolean): VoiceTriggerMode = if (fromSpaceLongPress) VoiceTriggerMode.HOLD else VoiceTriggerMode.TAP

    fun decideTrigger(state: VoiceInlineState): TriggerDecision = when (state) {
        VoiceInlineState.CONNECTING,
        VoiceInlineState.LISTENING,
        -> TriggerDecision.STOP_AND_FINALIZE

        VoiceInlineState.FINALIZING -> TriggerDecision.IGNORE

        VoiceInlineState.IDLE,
        VoiceInlineState.NOTICE,
        -> TriggerDecision.START_SESSION
    }

    /**
     * Spacebar long-press always ends on finger release (press-and-hold UX regardless of
     * persisted voice mode preference): cancel if dragged into the upward cancel zone,
     * otherwise finalize immediately.
     */
    fun decideSpaceLongPressRelease(
        state: VoiceInlineState,
        startedFromSpaceLongPress: Boolean,
        cancelled: Boolean = false,
    ): HoldReleaseDecision {
        if (!startedFromSpaceLongPress) return HoldReleaseDecision.NONE
        if (state != VoiceInlineState.LISTENING && state != VoiceInlineState.CONNECTING) {
            return HoldReleaseDecision.NONE
        }
        return if (cancelled) HoldReleaseDecision.CANCEL else HoldReleaseDecision.FINALIZE
    }

    fun isDragCancelActive(
        dyPx: Float,
        cancelThresholdPx: Float,
    ): Boolean = cancelThresholdPx > 0f && dyPx <= -cancelThresholdPx

    fun decideKeyInterception(
        state: VoiceInlineState,
        isVoiceTrigger: Boolean,
        isBackspace: Boolean,
        latestText: String,
    ): KeyInterceptDecision {
        if (!state.isActive || isVoiceTrigger) {
            return KeyInterceptDecision.PASSTHROUGH
        }
        if (state == VoiceInlineState.NOTICE) {
            return KeyInterceptDecision.DISMISS_NOTICE_AND_PASSTHROUGH
        }
        val hasInterimText = latestText.isNotBlank()
        return if (isBackspace) {
            if (hasInterimText) {
                KeyInterceptDecision.CANCEL_AND_CONSUME
            } else {
                KeyInterceptDecision.CANCEL_AND_PASSTHROUGH
            }
        } else {
            if (hasInterimText) {
                KeyInterceptDecision.COMMIT_AND_PASSTHROUGH
            } else {
                KeyInterceptDecision.CANCEL_AND_PASSTHROUGH
            }
        }
    }

    fun formatDuration(elapsedSeconds: Int): String {
        val clamped = elapsedSeconds.coerceAtLeast(0)
        val mm = clamped / 60
        val ss = clamped % 60
        return String.format(Locale.US, "%02d:%02d", mm, ss)
    }
}
