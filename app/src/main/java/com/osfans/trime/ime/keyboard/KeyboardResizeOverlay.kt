/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.osfans.trime.R
import com.osfans.trime.data.theme.ThemeManager
import com.osfans.trime.data.theme.ThemePrefs
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.imageResource
import kotlin.math.roundToInt

/**
 * Xiaoyi-style in-IME keyboard height resize overlay drawn directly over the live keyboard.
 *
 * Previews height smoothly in real time during drag or `−`/`+` step taps without recreating
 * `InputView` mid-gesture, then commits the final scale to [ThemePrefs.keyboardHeightScale]
 * once on confirm (`✓`).
 */
class KeyboardResizeOverlay(
    override val ctx: Context,
    private val onPreviewHeightPx: (Int) -> Unit,
    private val onRestoreHeightPx: () -> Unit,
    private val onCommitScale: (Int) -> Unit,
) : Ui {
    private var initialScale: Int = ThemePrefs.DEFAULT_KEYBOARD_HEIGHT_SCALE
    private var previewScale: Int = ThemePrefs.DEFAULT_KEYBOARD_HEIGHT_SCALE
    private var baseHeightPx: Int = 0

    private val dashedBorderView = DashedBlueFrameView(ctx)

    private val scaleLabel: TextView =
        ctx.textView {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = gravityCenter
            horizontalPadding = dp(10)
        }

    private val dragHandle: FrameLayout =
        ctx.frameLayout {
            background =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat())
                    setColor(ACCENT_BLUE)
                }
            val icon =
                imageView {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    imageResource = R.drawable.ic_baseline_height_24
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            add(
                icon,
                lParams(dp(22), dp(22)) {
                    gravity = gravityCenter
                },
            )
            setupDragListener(this)
        }

    private val resetButton =
        buildCircleButton(
            iconRes = R.drawable.ic_baseline_refresh_reversed_24,
            contentDesc = ctx.getString(R.string.keyboard_resize_reset),
        ) {
            updatePreviewScale(ThemePrefs.DEFAULT_KEYBOARD_HEIGHT_SCALE)
        }

    private val minusButton =
        buildStepButton("−") {
            updatePreviewScale(previewScale - STEP)
        }

    private val plusButton =
        buildStepButton("+") {
            updatePreviewScale(previewScale + STEP)
        }

    private val confirmButton =
        buildCircleButton(
            iconRes = R.drawable.ic_baseline_check_circle_24,
            contentDesc = ctx.getString(R.string.keyboard_resize_confirm),
            bgColor = ACCENT_BLUE,
        ) {
            confirmAndDismiss()
        }

    private val controlBar: LinearLayout =
        ctx.horizontalLayout {
            gravity = Gravity.CENTER_VERTICAL
            background =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(24).toFloat()
                    setColor(0xD924272E.toInt())
                }
            setPadding(dp(8), dp(6), dp(8), dp(6))
            add(resetButton, lParams(dp(38), dp(38)) { marginEnd = dp(6) })
            add(minusButton, lParams(dp(36), dp(36)))
            add(scaleLabel, lParams(wrapContent, dp(36)))
            add(plusButton, lParams(dp(36), dp(36)) { marginEnd = dp(6) })
            add(confirmButton, lParams(dp(38), dp(38)))
        }

    override val root: FrameLayout =
        ctx.frameLayout {
            isVisible = false
            isClickable = true
            isFocusable = true
            setBackgroundColor(SCRIM_COLOR)
            add(dashedBorderView, lParams(matchParent, matchParent))
            add(
                dragHandle,
                lParams(dp(44), dp(32)) {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                },
            )
            add(
                controlBar,
                lParams(wrapContent, wrapContent) {
                    gravity = Gravity.CENTER
                },
            )
        }

    val isShowing: Boolean
        get() = root.isVisible

    fun show(currentWindowHeightPx: Int) {
        initialScale = ThemeManager.prefs.keyboardHeightScale.getValue()
            .coerceIn(ThemePrefs.MIN_KEYBOARD_HEIGHT_SCALE, ThemePrefs.MAX_KEYBOARD_HEIGHT_SCALE)
        previewScale = initialScale
        baseHeightPx =
            if (currentWindowHeightPx > 0 && initialScale > 0) {
                (currentWindowHeightPx * 100f / initialScale).roundToInt()
            } else {
                0
            }
        refreshScaleLabel()
        root.isVisible = true
    }

    fun dismissWithoutSaving() {
        if (!root.isVisible) return
        root.isVisible = false
        onRestoreHeightPx()
    }

    private fun confirmAndDismiss() {
        val chosen = previewScale
        val changed = chosen != initialScale
        root.isVisible = false
        if (changed) {
            onCommitScale(chosen)
        } else {
            onRestoreHeightPx()
        }
    }

    private fun updatePreviewScale(rawScale: Int) {
        val snapped = snapScale(rawScale)
        if (snapped == previewScale) return
        previewScale = snapped
        refreshScaleLabel()
        if (baseHeightPx > 0) {
            val targetPx = (baseHeightPx * (previewScale / 100f)).roundToInt()
            onPreviewHeightPx(targetPx)
        }
    }

    private fun refreshScaleLabel() {
        scaleLabel.text = ctx.getString(R.string.keyboard_resize_percent, previewScale)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragListener(view: View) {
        var dragStartRawY = 0f
        var dragStartScale = ThemePrefs.DEFAULT_KEYBOARD_HEIGHT_SCALE
        val pxPerStep = ctx.dp(12).toFloat().coerceAtLeast(1f)

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = event.rawY
                    dragStartScale = previewScale
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    // Dragging upward (negative deltaY) increases keyboard height.
                    val deltaY = dragStartRawY - event.rawY
                    val steps = (deltaY / pxPerStep).roundToInt()
                    updatePreviewScale(dragStartScale + steps * STEP)
                    true
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                -> true

                else -> false
            }
        }
    }

    private fun buildCircleButton(
        iconRes: Int,
        contentDesc: String,
        bgColor: Int = 0x33FFFFFF,
        onClick: () -> Unit,
    ): ImageView = ctx.imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(8), dp(8), dp(8), dp(8))
        imageResource = iconRes
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = contentDesc
        background =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
            }
        setOnClickListener { onClick() }
    }

    private fun buildStepButton(
        symbol: String,
        onClick: () -> Unit,
    ): TextView = ctx.textView {
        text = symbol
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = gravityCenter
        background =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)
            }
        setOnClickListener { onClick() }
    }

    private class DashedBlueFrameView(context: Context) : View(context) {
        private val strokePaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = context.dp(2f)
                color = ACCENT_BLUE
                pathEffect = DashPathEffect(floatArrayOf(context.dp(5f), context.dp(4f)), 0f)
            }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = strokePaint.strokeWidth / 2f
            rect.set(inset, inset, width - inset, height - inset)
            canvas.drawRect(rect, strokePaint)
        }
    }

    companion object {
        private const val STEP = 5
        private const val ACCENT_BLUE = 0xFF0A59F7.toInt()
        private const val SCRIM_COLOR = 0x7A000000

        fun snapScale(raw: Int): Int {
            val clamped = raw.coerceIn(ThemePrefs.MIN_KEYBOARD_HEIGHT_SCALE, ThemePrefs.MAX_KEYBOARD_HEIGHT_SCALE)
            return ((clamped + STEP / 2) / STEP) * STEP
        }
    }
}
