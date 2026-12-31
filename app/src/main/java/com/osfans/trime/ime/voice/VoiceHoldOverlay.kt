/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import com.osfans.trime.R
import com.osfans.trime.data.theme.ThemeScope
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import kotlin.math.PI
import kotlin.math.sin

/**
 * Xiaoyi-style floating hold-to-talk voice card displayed over keyboard rows 1–3
 * while keeping row 4 (including the held Spacebar) and top toolbar visible underneath.
 *
 * Strictly non-clickable/non-focusable so it never steals touch events from the held Spacebar.
 */
class VoiceHoldOverlay(
    override val ctx: Context,
    private val scope: ThemeScope,
) : Ui {
    data class RenderState(
        val visible: Boolean,
        val mode: VoiceInlineState = VoiceInlineState.IDLE,
        val elapsedSeconds: Int = 0,
        val latestText: String = "",
        val cancelling: Boolean = false,
    )

    private var lastState: RenderState = RenderState(visible = false)

    private val cardBackground =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(18).toFloat()
        }

    private val topStatusLabel: TextView =
        ctx.textView {
            textSize = 13.5f
            isSingleLine = true
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.CENTER
            ellipsize = TextUtils.TruncateAt.START
        }

    private val waveformView = SymmetricWaveformView(ctx)

    private val bottomHintLabel: TextView =
        ctx.textView {
            textSize = 13.5f
            isSingleLine = true
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.CENTER
            ellipsize = TextUtils.TruncateAt.END
        }

    private val cardLayout: LinearLayout =
        ctx.verticalLayout {
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBackground
            elevation = dp(8).toFloat()
            isClickable = false
            isFocusable = false
            setPadding(dp(18), dp(14), dp(18), dp(14))
            add(
                topStatusLabel,
                lParams(matchParent, wrapContent),
            )
            add(
                waveformView,
                lParams(matchParent, 0, weight = 1f) {
                    topMargin = dp(8)
                    bottomMargin = dp(8)
                },
            )
            add(
                bottomHintLabel,
                lParams(matchParent, wrapContent),
            )
        }

    override val root: FrameLayout =
        ctx.frameLayout {
            isVisible = false
            isClickable = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
            add(
                cardLayout,
                lParams(matchParent, matchParent) {
                    marginStart = dp(12)
                    marginEnd = dp(12)
                    topMargin = dp(8)
                    bottomMargin = dp(4)
                },
            )
        }

    init {
        applyThemeColors()
    }

    fun render(state: RenderState) {
        lastState = state
        if (!state.visible) {
            root.isVisible = false
            waveformView.setAnimating(false)
            return
        }

        val isDark = isDarkTheme()
        applyThemeColors(isDark)

        val duration = VoiceInlineDecision.formatDuration(state.elapsedSeconds)
        if (state.latestText.isNotBlank()) {
            topStatusLabel.ellipsize = TextUtils.TruncateAt.START
            topStatusLabel.text = "$duration · ${state.latestText}"
        } else if (state.mode == VoiceInlineState.CONNECTING) {
            topStatusLabel.ellipsize = TextUtils.TruncateAt.END
            topStatusLabel.text = ctx.getString(R.string.voice_status_connecting)
        } else {
            topStatusLabel.ellipsize = TextUtils.TruncateAt.END
            topStatusLabel.text = ctx.getString(R.string.voice_hold_listening_header, duration)
        }

        if (state.cancelling) {
            bottomHintLabel.text = ctx.getString(R.string.voice_hold_release_to_cancel)
            bottomHintLabel.setTextColor(CANCEL_RED)
            bottomHintLabel.setTypeface(null, Typeface.BOLD)
            waveformView.setBarColor(CANCEL_RED)
        } else {
            bottomHintLabel.text = ctx.getString(R.string.voice_hold_hint_default)
            bottomHintLabel.setTextColor(if (isDark) DARK_HINT_TEXT else LIGHT_HINT_TEXT)
            bottomHintLabel.setTypeface(null, Typeface.NORMAL)
            waveformView.setBarColor(if (isDark) DARK_WAVE_BLUE else LIGHT_WAVE_BLUE)
        }

        root.isVisible = true
        waveformView.setAnimating(true)
    }

    fun updateAmplitude(level: Float) {
        if (!lastState.visible) return
        waveformView.pushAmplitude(level)
    }

    fun hide() {
        render(RenderState(visible = false))
    }

    fun refreshColors() {
        applyThemeColors()
        if (lastState.visible) {
            render(lastState)
        }
    }

    private fun applyThemeColors(isDark: Boolean = isDarkTheme()) {
        cardBackground.setColor(if (isDark) DARK_CARD_BG else LIGHT_CARD_BG)
        topStatusLabel.setTextColor(if (isDark) DARK_MUTED_TEXT else LIGHT_MUTED_TEXT)
        if (lastState.cancelling) {
            bottomHintLabel.setTextColor(CANCEL_RED)
            waveformView.setBarColor(CANCEL_RED)
        } else {
            bottomHintLabel.setTextColor(if (isDark) DARK_HINT_TEXT else LIGHT_HINT_TEXT)
            waveformView.setBarColor(if (isDark) DARK_WAVE_BLUE else LIGHT_WAVE_BLUE)
        }
    }

    private fun isDarkTheme(): Boolean {
        val bg =
            runCatching { scope.colors.keyboardBackground }
                .getOrNull()
                ?.takeIf { Color.alpha(it) > 32 }
                ?: runCatching { scope.colors.backColor }
                    .getOrNull()
                    ?.takeIf { Color.alpha(it) > 32 }
                ?: Color.WHITE
        return ColorUtils.calculateLuminance(ColorUtils.setAlphaComponent(bg, 255)) < 0.35
    }

    /**
     * Sleek 48-bar symmetric vertical audio waveform driven by real RMS amplitude.
     * Allocation-free during [onDraw] and stops animation automatically on hide/detach.
     */
    private class SymmetricWaveformView(context: Context) : View(context) {
        private val barCount = 48
        private val barLevels = FloatArray(barCount)
        private val envelope = FloatArray(barCount) { idx ->
            val norm = (idx - (barCount - 1) / 2f) / ((barCount - 1) / 2f)
            val bell = 1f - norm * norm
            0.22f + 0.78f * bell * bell
        }

        private val barPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = context.dp(2.2f)
                color = LIGHT_WAVE_BLUE
            }

        private var targetAmplitude = 0.08f
        private var smoothedAmplitude = 0.08f
        private var animating = false
        private var startTimeMs = 0L

        private val frameRunnable =
            object : Runnable {
                override fun run() {
                    if (!animating || !isAttachedToWindow) return
                    stepWave()
                    invalidate()
                    postOnAnimation(this)
                }
            }

        fun setBarColor(@ColorInt color: Int) {
            if (barPaint.color != color) {
                barPaint.color = color
                invalidate()
            }
        }

        fun pushAmplitude(level: Float) {
            targetAmplitude = level.coerceIn(0f, 1f)
        }

        fun setAnimating(active: Boolean) {
            if (animating == active) return
            animating = active
            removeCallbacks(frameRunnable)
            if (active) {
                startTimeMs = SystemClock.uptimeMillis()
                targetAmplitude = 0.1f
                smoothedAmplitude = 0.1f
                barLevels.fill(0.08f)
                if (isAttachedToWindow) {
                    postOnAnimation(frameRunnable)
                }
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (animating) {
                removeCallbacks(frameRunnable)
                postOnAnimation(frameRunnable)
            }
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(frameRunnable)
            super.onDetachedFromWindow()
        }

        private fun stepWave() {
            // Fast attack, smooth decay for responsive voice feedback.
            val alpha = if (targetAmplitude > smoothedAmplitude) 0.42f else 0.16f
            smoothedAmplitude += (targetAmplitude - smoothedAmplitude) * alpha
            // Gently decay target so silence settles back to an organic idle ripple.
            targetAmplitude *= 0.92f

            val elapsedSec = (SystemClock.uptimeMillis() - startTimeMs) / 1000f
            val center = (barCount - 1) / 2f
            for (i in 0 until barCount) {
                val dist = kotlin.math.abs(i - center) / center
                val phase1 = sin((elapsedSec * 7.5 - dist * 5.2) * PI * 0.5).toFloat()
                val phase2 = sin((elapsedSec * 4.3 + dist * 8.1) * PI * 0.5).toFloat()
                val ripple = 0.5f + 0.35f * phase1 + 0.15f * phase2
                val activeBoost = smoothedAmplitude.coerceIn(0.06f, 1f)
                val target = (0.10f + activeBoost * ripple * envelope[i]).coerceIn(0.08f, 1f)
                barLevels[i] += (target - barLevels[i]) * 0.35f
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val padX = paddingLeft.toFloat() + barPaint.strokeWidth
            val usableW = (w - padX * 2f).coerceAtLeast(1f)
            val stepX = usableW / (barCount - 1).coerceAtLeast(1)
            val centerY = h * 0.5f
            val maxHalfH = (h * 0.42f).coerceAtLeast(barPaint.strokeWidth)
            val minHalfH = context.dp(2.5f)

            for (i in 0 until barCount) {
                val x = padX + i * stepX
                val halfH = minHalfH + (maxHalfH - minHalfH) * barLevels[i]
                canvas.drawLine(x, centerY - halfH, x, centerY + halfH, barPaint)
            }
        }
    }

    companion object {
        private const val LIGHT_CARD_BG = 0xFFFFFFFF.toInt()
        private const val DARK_CARD_BG = 0xFF333333.toInt()
        private const val LIGHT_MUTED_TEXT = 0xFF7A808A.toInt()
        private const val DARK_MUTED_TEXT = 0xFFA2A8B2.toInt()
        private const val LIGHT_HINT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_HINT_TEXT = 0xFFE6E8EC.toInt()
        private const val LIGHT_WAVE_BLUE = 0xFF0A59F7.toInt()
        private const val DARK_WAVE_BLUE = 0xFF3D8BFF.toInt()
        private const val CANCEL_RED = 0xFFE53935.toInt()
    }
}
