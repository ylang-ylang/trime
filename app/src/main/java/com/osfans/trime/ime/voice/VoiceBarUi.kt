/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import com.osfans.trime.R
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.util.rippleDrawable
import io.voicebridge.core.VoiceBridgeTextUtils
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.imageResource

/**
 * Compact 40dp inline voice input bar hosted inside [com.osfans.trime.ime.bar.InputBarDelegate].
 *
 * Keeps the live keyboard visible and interactive underneath at all times while displaying
 * live mic amplitude, elapsed timer + streaming tail preview, and generous one-tap controls.
 */
class VoiceBarUi(
    override val ctx: Context,
    private val scope: ThemeScope,
    private val isVoiceBarActive: () -> Boolean,
    private val onStopOrDone: () -> Unit,
    private val onCancel: () -> Unit,
    private val onNoticeAction: () -> Unit,
) : Ui {
    data class RenderState(
        val mode: VoiceInlineState,
        val elapsedSeconds: Int = 0,
        val latestText: String = "",
        val latestStableLen: Int = 0,
        val fallbackBuffering: Boolean = false,
        val noticeMessage: String = "",
        val noticeAction: VoiceNoticeAction = VoiceNoticeAction.NONE,
    )

    private var lastRenderState: RenderState? = null

    private val pulseRingDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(RECORDING_RED)
        }

    private val pillShapeDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(14).toFloat()
        }

    private val pillInsetDrawable =
        InsetDrawable(
            pillShapeDrawable,
            ctx.dp(2),
            ctx.dp(6),
            ctx.dp(2),
            ctx.dp(6),
        )

    private val pulseRingView: View =
        ctx.view(::View) {
            background = pulseRingDrawable
            alpha = 0f
        }

    private val micIconView: ImageView =
        ctx.imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageResource = R.drawable.ic_baseline_mic_24
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    private val micIndicator =
        ctx.frameLayout {
            clipChildren = false
            clipToPadding = false
            add(
                pulseRingView,
                lParams(dp(20), dp(20)) {
                    gravity = gravityCenter
                },
            )
            add(
                micIconView,
                lParams(dp(18), dp(18)) {
                    gravity = gravityCenter
                },
            )
        }

    private val statusTextView: TextView =
        ctx.textView {
            textSize = 14f
            isSingleLine = true
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            ellipsize = TextUtils.TruncateAt.END
        }

    private val contentArea: LinearLayout =
        ctx.horizontalLayout {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPaddingRelative(dp(4), 0, dp(4), 0)
            add(
                micIndicator,
                lParams(dp(30), dp(30)) {
                    marginEnd = dp(4)
                },
            )
            add(
                statusTextView,
                lParams(0, matchParent, weight = 1f),
            )
            setOnClickListener {
                if (!isVoiceBarActive()) return@setOnClickListener
                if (lastRenderState?.mode == VoiceInlineState.LISTENING) {
                    onStopOrDone()
                }
            }
        }

    private val noticeActionButton: TextView =
        ctx.textView {
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            includeFontPadding = false
            gravity = gravityCenter
            horizontalPadding = dp(12)
            minWidth = dp(48)
            background = pillInsetDrawable
            isVisible = false
            setOnClickListener {
                if (!isVoiceBarActive()) return@setOnClickListener
                onNoticeAction()
            }
        }

    private val doneButton: ImageView =
        ctx.imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            imageResource = R.drawable.ic_baseline_check_circle_24
            contentDescription = ctx.getString(R.string.voice_stop_and_commit)
            isVisible = false
            setOnClickListener {
                if (!isVoiceBarActive()) return@setOnClickListener
                onStopOrDone()
            }
        }

    private val cancelButton: ImageView =
        ctx.imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            imageResource = R.drawable.ic_baseline_close_24
            contentDescription = ctx.getString(R.string.cancel)
            setOnClickListener {
                if (!isVoiceBarActive()) return@setOnClickListener
                onCancel()
            }
        }

    private var breathingAnimator: ObjectAnimator? = null

    override val root: LinearLayout =
        ctx.horizontalLayout {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPaddingRelative(dp(4), 0, dp(2), 0)
            add(
                contentArea,
                lParams(0, matchParent, weight = 1f),
            )
            add(
                noticeActionButton,
                lParams(wrapContent, matchParent) {
                    marginEnd = dp(2)
                },
            )
            add(
                doneButton,
                lParams(dp(38), matchParent),
            )
            add(
                cancelButton,
                lParams(dp(38), matchParent),
            )
            addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit

                    override fun onViewDetachedFromWindow(v: View) {
                        stopAnimationsAndReset()
                    }
                },
            )
        }

    init {
        applyThemeColors()
    }

    fun render(state: RenderState) {
        lastRenderState = state
        val primaryColor = resolvePrimaryTextColor()
        val secondaryColor = resolveSecondaryTextColor(primaryColor)

        when (state.mode) {
            VoiceInlineState.IDLE -> {
                stopAnimationsAndReset()
                contentArea.isClickable = false
                doneButton.isVisible = false
                noticeActionButton.isVisible = false
                cancelButton.isVisible = false
                statusTextView.text = ""
            }

            VoiceInlineState.CONNECTING -> {
                resetAmplitudeRing()
                micIconView.imageTintList = ColorStateList.valueOf(secondaryColor)
                startBreathingPulse()
                contentArea.isClickable = false
                doneButton.isVisible = true
                noticeActionButton.isVisible = false
                cancelButton.isVisible = true
                statusTextView.ellipsize = TextUtils.TruncateAt.END
                statusTextView.setTextColor(secondaryColor)
                statusTextView.text = ctx.getString(R.string.voice_status_connecting)
            }

            VoiceInlineState.LISTENING -> {
                stopBreathingPulse()
                micIconView.imageTintList = ColorStateList.valueOf(RECORDING_RED)
                pulseRingDrawable.setColor(RECORDING_RED)
                if (pulseRingView.alpha == 0f) {
                    pulseRingView.scaleX = 1f
                    pulseRingView.scaleY = 1f
                    pulseRingView.alpha = BASE_PULSE_ALPHA
                }
                contentArea.isClickable = true
                doneButton.isVisible = true
                noticeActionButton.isVisible = false
                cancelButton.isVisible = true
                renderListeningText(state, primaryColor, secondaryColor)
            }

            VoiceInlineState.FINALIZING -> {
                resetAmplitudeRing()
                micIconView.imageTintList = ColorStateList.valueOf(secondaryColor)
                startBreathingPulse()
                contentArea.isClickable = false
                doneButton.isVisible = false
                noticeActionButton.isVisible = false
                cancelButton.isVisible = true
                statusTextView.ellipsize = TextUtils.TruncateAt.END
                statusTextView.setTextColor(secondaryColor)
                statusTextView.text = ctx.getString(R.string.voice_status_finalizing)
            }

            VoiceInlineState.NOTICE -> {
                stopAnimationsAndReset()
                micIconView.imageTintList = ColorStateList.valueOf(secondaryColor)
                contentArea.isClickable = false
                doneButton.isVisible = false
                cancelButton.isVisible = true
                statusTextView.ellipsize = TextUtils.TruncateAt.END
                statusTextView.setTextColor(primaryColor)
                statusTextView.text = state.noticeMessage
                bindNoticeAction(state.noticeAction)
            }
        }
    }

    /**
     * Allocation-free amplitude update called on the main thread during [VoiceInlineState.LISTENING].
     */
    fun updateAmplitude(level: Float) {
        if (lastRenderState?.mode != VoiceInlineState.LISTENING) return
        val clamped = level.coerceIn(0f, 1f)
        val scale = 1.0f + clamped * 0.45f
        pulseRingView.scaleX = scale
        pulseRingView.scaleY = scale
        pulseRingView.alpha = BASE_PULSE_ALPHA + clamped * 0.36f
    }

    fun stopAnimationsAndReset() {
        stopBreathingPulse()
        resetAmplitudeRing()
    }

    /** Restyles the inline voice bar after a scheme switch without rebuilding views. */
    fun refreshColors() {
        applyThemeColors()
        lastRenderState?.let { render(it) }
    }

    private fun renderListeningText(
        state: RenderState,
        @ColorInt primaryColor: Int,
        @ColorInt secondaryColor: Int,
    ) {
        val duration = VoiceInlineDecision.formatDuration(state.elapsedSeconds)
        if (state.latestText.isBlank()) {
            statusTextView.ellipsize = TextUtils.TruncateAt.END
            statusTextView.setTextColor(secondaryColor)
            statusTextView.text =
                if (state.fallbackBuffering) {
                    ctx.getString(R.string.voice_status_buffering_timer, duration)
                } else {
                    ctx.getString(R.string.voice_status_listening_timer, duration)
                }
            return
        }

        statusTextView.ellipsize = TextUtils.TruncateAt.START
        val split = VoiceBridgeTextUtils.splitTextByStableLen(state.latestText, state.latestStableLen)
        val ssb = SpannableStringBuilder()
        val prefix = "$duration · "
        ssb.append(prefix)
        ssb.setSpan(
            ForegroundColorSpan(secondaryColor),
            0,
            prefix.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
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
        statusTextView.text = ssb
    }

    private fun bindNoticeAction(action: VoiceNoticeAction) {
        when (action) {
            VoiceNoticeAction.NONE -> {
                noticeActionButton.isVisible = false
            }

            VoiceNoticeAction.OPEN_SETTINGS -> {
                noticeActionButton.text = ctx.getString(R.string.voice_go_to_settings)
                noticeActionButton.isVisible = true
            }

            VoiceNoticeAction.GRANT_PERMISSION -> {
                noticeActionButton.text = ctx.getString(R.string.voice_grant_permission_action)
                noticeActionButton.isVisible = true
            }

            VoiceNoticeAction.RETRY -> {
                noticeActionButton.text = ctx.getString(R.string.voice_retry_action)
                noticeActionButton.isVisible = true
            }
        }
    }

    private fun startBreathingPulse() {
        val existing = breathingAnimator
        if (existing != null && existing.isRunning) return
        breathingAnimator =
            ObjectAnimator.ofFloat(micIconView, View.ALPHA, 1f, 0.35f).apply {
                duration = 650L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
    }

    private fun stopBreathingPulse() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        micIconView.alpha = 1f
    }

    private fun resetAmplitudeRing() {
        pulseRingView.scaleX = 1f
        pulseRingView.scaleY = 1f
        pulseRingView.alpha = 0f
    }

    private fun applyThemeColors() {
        val primaryTextColor = resolvePrimaryTextColor()
        val secondaryTextColor = resolveSecondaryTextColor(primaryTextColor)
        val barBgOpaque = resolveOpaqueBarBackground()
        val rippleColor = ColorUtils.setAlphaComponent(primaryTextColor, 36)

        val doneTint = resolveAccentIconColor(barBgOpaque, primaryTextColor)
        doneButton.imageTintList = ColorStateList.valueOf(doneTint)
        doneButton.background = rippleDrawable(rippleColor)

        cancelButton.imageTintList = ColorStateList.valueOf(secondaryTextColor)
        cancelButton.background = rippleDrawable(rippleColor)

        contentArea.background = rippleDrawable(rippleColor)

        val (pillBg, pillText) = resolveNoticePillColors(barBgOpaque, primaryTextColor)
        pillShapeDrawable.setColor(pillBg)
        noticeActionButton.setTextColor(pillText)
    }

    @ColorInt
    private fun resolvePrimaryTextColor(): Int = runCatching { scope.colors.candidateTextColor }.getOrDefault(Color.DKGRAY)

    @ColorInt
    private fun resolveSecondaryTextColor(@ColorInt fallbackPrimary: Int): Int {
        val comment = runCatching { scope.colors.commentTextColor }.getOrNull()
        return if (comment != null && Color.alpha(comment) > 32 && comment != fallbackPrimary) {
            comment
        } else {
            ColorUtils.setAlphaComponent(fallbackPrimary, 172)
        }
    }

    @ColorInt
    private fun resolveOpaqueBarBackground(): Int {
        val raw =
            runCatching { scope.colors.candidateBackground }
                .getOrNull()
                ?.takeIf { Color.alpha(it) > 32 }
                ?: runCatching { scope.colors.backColor }
                    .getOrNull()
                    ?.takeIf { Color.alpha(it) > 32 }
                ?: Color.WHITE
        return ColorUtils.setAlphaComponent(raw, 255)
    }

    @ColorInt
    private fun resolveAccentIconColor(
        @ColorInt barBgOpaque: Int,
        @ColorInt primaryTextColor: Int,
    ): Int {
        val hilitedBg = runCatching { scope.colors.hilitedCandidateBackColor }.getOrNull()
        if (hilitedBg != null && Color.alpha(hilitedBg) >= 180) {
            val opaque = ColorUtils.setAlphaComponent(hilitedBg, 255)
            if (ColorUtils.calculateContrast(opaque, barBgOpaque) >= 3.0) {
                return opaque
            }
        }
        val hilitedText = runCatching { scope.colors.hilitedCandidateTextColor }.getOrNull()
        if (hilitedText != null && Color.alpha(hilitedText) >= 180) {
            val opaque = ColorUtils.setAlphaComponent(hilitedText, 255)
            if (ColorUtils.calculateContrast(opaque, barBgOpaque) >= 3.0) {
                return opaque
            }
        }
        return if (ColorUtils.calculateContrast(DEFAULT_ACCENT_BLUE, barBgOpaque) >= 3.0) {
            DEFAULT_ACCENT_BLUE
        } else {
            primaryTextColor
        }
    }

    private fun resolveNoticePillColors(
        @ColorInt barBgOpaque: Int,
        @ColorInt primaryTextColor: Int,
    ): Pair<Int, Int> {
        val hilitedBg = runCatching { scope.colors.hilitedCandidateBackColor }.getOrNull()
        if (hilitedBg != null && Color.alpha(hilitedBg) >= 180) {
            val opaqueBg = ColorUtils.setAlphaComponent(hilitedBg, 255)
            if (ColorUtils.calculateContrast(opaqueBg, barBgOpaque) >= 2.2) {
                val themeText = runCatching { scope.colors.hilitedCandidateTextColor }.getOrNull()
                val resolvedText =
                    if (themeText != null &&
                        Color.alpha(themeText) >= 180 &&
                        ColorUtils.calculateContrast(ColorUtils.setAlphaComponent(themeText, 255), opaqueBg) >= 4.5
                    ) {
                        ColorUtils.setAlphaComponent(themeText, 255)
                    } else if (ColorUtils.calculateContrast(Color.WHITE, opaqueBg) >=
                        ColorUtils.calculateContrast(Color.BLACK, opaqueBg)
                    ) {
                        Color.WHITE
                    } else {
                        Color.BLACK
                    }
                return opaqueBg to resolvedText
            }
        }
        val tonalBg = ColorUtils.setAlphaComponent(primaryTextColor, 30)
        return tonalBg to primaryTextColor
    }

    companion object {
        private const val RECORDING_RED = 0xFFE53935.toInt()
        private const val DEFAULT_ACCENT_BLUE = 0xFF3266A0.toInt()
        private const val BASE_PULSE_ALPHA = 0.16f
    }
}
