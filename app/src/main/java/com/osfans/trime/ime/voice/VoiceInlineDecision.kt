/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import java.util.Locale

/**
 * Pure Kotlin state and decision rules for the inline voice input bar.
 *
 * Intentionally free of Android framework dependencies so every transition,
 * key-interception rule, spacebar hold-release rule, and timer formatting
 * rule is covered by fast JVM unit tests.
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

    enum class TriggerDecision {
        START_SESSION,
        STOP_AND_FINALIZE,
        IGNORE,
    }

    enum class KeyInterceptDecision {
        PASSTHROUGH,
        DISMISS_NOTICE_AND_PASSTHROUGH,
        CANCEL_AND_CONSUME,
        CANCEL_AND_PASSTHROUGH,
        COMMIT_AND_PASSTHROUGH,
    }

    fun decideTrigger(state: VoiceInlineState): TriggerDecision = when (state) {
        VoiceInlineState.CONNECTING,
        VoiceInlineState.LISTENING,
        -> TriggerDecision.STOP_AND_FINALIZE

        VoiceInlineState.FINALIZING -> TriggerDecision.IGNORE

        VoiceInlineState.IDLE,
        VoiceInlineState.NOTICE,
        -> TriggerDecision.START_SESSION
    }

    fun decideSpaceLongPressRelease(
        state: VoiceInlineState,
        startedFromSpaceLongPress: Boolean,
        isHoldMode: Boolean,
    ): Boolean = startedFromSpaceLongPress &&
        isHoldMode &&
        (state == VoiceInlineState.LISTENING || state == VoiceInlineState.CONNECTING)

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
