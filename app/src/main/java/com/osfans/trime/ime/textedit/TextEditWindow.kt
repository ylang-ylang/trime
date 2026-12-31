/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.textedit

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.osfans.trime.R
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.clipboard.ClipboardWindow
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.CommonKeyboardActionListener
import com.osfans.trime.ime.keyboard.GestureFrame
import com.osfans.trime.ime.keyboard.InputFeedbackManager
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.util.rippleDrawable
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.imageResource
import kotlin.math.min

/**
 * Xiaoyi-style L3 Text Editing / Cursor Control board window.
 *
 * Left half: Circular 4-way D-Pad (with hold-to-repeat) around a center `选择` toggle button,
 * plus round Home (`|<`) and End (`>|`) buttons underneath.
 * Right half: 2×3 rounded action card grid (`全选`, `⌫`, `复制`, `↵`, `粘贴`, `剪贴板`).
 */
class TextEditWindow(di: DI) : BoardWindow.BarBoardWindow(di) {
    override val showTitle: Boolean = false

    private val service: TrimeInputMethodService by instance()
    private val scope: ThemeScope by instance()
    private val windowManager: BoardWindowManager by instance()
    private val commonKeyboardActionListener: CommonKeyboardActionListener by instance()

    private val controller = TextEditController()

    private var viewCreated = false
    private var barCreated = false
    private lateinit var dpadView: CircularDpadView
    private lateinit var collapseButton: ImageView
    private lateinit var headerTitle: TextView
    private val cardViews = mutableListOf<Pair<View, TextView?>>()
    private val cardIconViews = mutableListOf<Pair<View, ImageView>>()
    private val roundButtons = mutableListOf<Pair<View, TextView>>()

    private val barView by lazy {
        context.horizontalLayout {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(4), 0, dp(8), 0)
            collapseButton =
                imageView {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    imageResource = R.drawable.ic_baseline_expand_less_24
                    contentDescription = context.getString(R.string.text_edit_collapse)
                    setOnClickListener {
                        windowManager.attachWindow(KeyboardWindow)
                    }
                }
            headerTitle =
                textView {
                    text = context.getString(R.string.text_edit_title)
                    textSize = 15.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(dp(6), 0, 0, 0)
                }
            add(collapseButton, lParams(dp(40), matchParent))
            add(headerTitle, lParams(wrapContent, matchParent))
        }
    }

    private val rootView by lazy { buildRootView() }

    override fun onCreateBarView(): View {
        val bar = barView
        barCreated = true
        applyBarThemeColors()
        return bar
    }

    override fun onCreateView(): View {
        val v = rootView
        viewCreated = true
        applyBodyThemeColors()
        return v
    }

    override fun onAttached() {
        controller.reset()
        if (viewCreated) {
            dpadView.setSelecting(false)
        }
        if (barCreated) {
            applyBarThemeColors()
        }
    }

    override fun onDetached() {
        if (viewCreated) {
            dpadView.stopRepeat()
        }
        controller.reset()
    }

    override fun refreshColors() {
        if (barCreated) {
            applyBarThemeColors()
        }
        if (viewCreated) {
            applyBodyThemeColors()
        }
    }

    private fun buildRootView(): View = context.horizontalLayout {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(10))

        // Left half: Circular D-Pad + Home/End round buttons
        val leftColumn =
            verticalLayout {
                gravity = Gravity.CENTER
                dpadView =
                    CircularDpadView(
                        context = context,
                        selectLabel = context.getString(R.string.text_edit_select),
                        onDirection = { dir -> sendNavigation(dir) },
                        onToggleSelect = {
                            val active = controller.toggleSelecting()
                            dpadView.setSelecting(active)
                        },
                    )
                val homeBtn = buildRoundNavButton("|<") { sendNavigation(TextEditController.Direction.HOME) }
                val endBtn = buildRoundNavButton(">|") { sendNavigation(TextEditController.Direction.END) }
                val navBottomRow =
                    horizontalLayout {
                        gravity = Gravity.CENTER_VERTICAL
                        add(homeBtn, lParams(dp(38), dp(38)))
                        add(View(context), lParams(0, dp(1), weight = 1f))
                        add(endBtn, lParams(dp(38), dp(38)))
                    }
                add(
                    dpadView,
                    lParams(dp(156), dp(156)),
                )
                add(
                    navBottomRow,
                    lParams(dp(156), dp(40)) {
                        topMargin = dp(4)
                    },
                )
            }

        // Right half: 2×3 rounded action cards
        val rightGrid =
            verticalLayout {
                gravity = Gravity.CENTER
                add(
                    buildCardRow(
                        buildTextCard(context.getString(R.string.text_edit_select_all)) {
                            sendAction(TextEditController.Action.SELECT_ALL)
                        },
                        buildIconCard(
                            iconRes = R.drawable.ic_baseline_backspace_24,
                            contentDesc = context.getString(R.string.text_edit_backspace),
                            repeatable = true,
                        ) {
                            sendAction(TextEditController.Action.BACKSPACE)
                        },
                    ),
                    lParams(matchParent, 0, weight = 1f) {
                        bottomMargin = dp(8)
                    },
                )
                add(
                    buildCardRow(
                        buildTextCard(context.getString(R.string.text_edit_copy)) {
                            sendAction(TextEditController.Action.COPY)
                        },
                        buildTextCard("↵") {
                            sendAction(TextEditController.Action.ENTER)
                        },
                    ),
                    lParams(matchParent, 0, weight = 1f) {
                        bottomMargin = dp(8)
                    },
                )
                add(
                    buildCardRow(
                        buildTextCard(context.getString(R.string.text_edit_paste)) {
                            sendAction(TextEditController.Action.PASTE)
                        },
                        buildTextCard(context.getString(R.string.clipboard)) {
                            windowManager.attachWindow(ClipboardWindow(di))
                        },
                    ),
                    lParams(matchParent, 0, weight = 1f),
                )
            }

        add(
            leftColumn,
            lParams(0, matchParent, weight = 1f) {
                marginEnd = dp(8)
            },
        )
        add(
            rightGrid,
            lParams(0, matchParent, weight = 1f),
        )
    }

    private fun buildCardRow(
        left: View,
        right: View,
    ): LinearLayout = context.horizontalLayout {
        add(
            left,
            lParams(0, matchParent, weight = 1f) {
                marginEnd = dp(8)
            },
        )
        add(
            right,
            lParams(0, matchParent, weight = 1f),
        )
    }

    private fun buildTextCard(
        labelText: String,
        onClickAction: () -> Unit,
    ): View {
        val tv =
            context.textView {
                text = labelText
                textSize = 15f
                gravity = gravityCenter
                isSingleLine = true
            }
        val frame =
            GestureFrame(context).apply {
                add(tv, lParams(matchParent, matchParent))
                onClick = { onClickAction() }
            }
        cardViews += frame to tv
        return frame
    }

    private fun buildIconCard(
        iconRes: Int,
        contentDesc: String,
        repeatable: Boolean = false,
        onClickAction: () -> Unit,
    ): View {
        val iv =
            context.imageView {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                imageResource = iconRes
                contentDescription = contentDesc
            }
        val frame =
            GestureFrame(context).apply {
                isRepeatable = repeatable
                add(
                    iv,
                    lParams(dp(22), dp(22)) {
                        gravity = gravityCenter
                    },
                )
                onClick = { onClickAction() }
            }
        cardIconViews += frame to iv
        return frame
    }

    private fun buildRoundNavButton(
        symbol: String,
        onClickAction: () -> Unit,
    ): View {
        val tv =
            context.textView {
                text = symbol
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = gravityCenter
            }
        val frame =
            GestureFrame(context).apply {
                add(tv, lParams(matchParent, matchParent))
                onClick = { onClickAction() }
            }
        roundButtons += frame to tv
        return frame
    }

    private fun sendNavigation(direction: TextEditController.Direction) {
        val dispatch = controller.dispatchNavigation(direction)
        commonKeyboardActionListener.listener.onKey(dispatch.keyCode, dispatch.metaState)
    }

    private fun sendAction(action: TextEditController.Action) {
        val dispatch = controller.dispatchAction(action)
        dpadView.setSelecting(controller.selecting)
        val menuId =
            when (action) {
                TextEditController.Action.SELECT_ALL -> android.R.id.selectAll

                TextEditController.Action.COPY -> android.R.id.copy

                TextEditController.Action.PASTE -> android.R.id.paste

                TextEditController.Action.BACKSPACE,
                TextEditController.Action.ENTER,
                -> 0
            }
        if (menuId != 0 && service.currentInputConnection?.performContextMenuAction(menuId) == true) {
            return
        }
        commonKeyboardActionListener.listener.onKey(dispatch.keyCode, dispatch.metaState)
    }

    private fun applyBarThemeColors() {
        if (!::collapseButton.isInitialized || !::headerTitle.isInitialized) return
        val dark = isDarkTheme()
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
        val rippleColor = ColorUtils.setAlphaComponent(textColor, 34)

        collapseButton.imageTintList = ColorStateList.valueOf(textColor)
        collapseButton.background = rippleDrawable(rippleColor)
        headerTitle.setTextColor(textColor)
    }

    private fun applyBodyThemeColors() {
        val dark = isDarkTheme()
        val cardBg = if (dark) DARK_CARD_BG else LIGHT_CARD_BG
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
        val accentBlue = if (dark) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
        val dividerColor = if (dark) DARK_DIVIDER else LIGHT_DIVIDER

        dpadView.applyColors(
            wheelBg = cardBg,
            dividerColor = dividerColor,
            textColor = textColor,
            accentBlue = accentBlue,
            pressedSectorBg = ColorUtils.setAlphaComponent(accentBlue, 42),
        )

        val cardRadius = context.dp(10).toFloat()
        for ((view, tv) in cardViews) {
            view.background = roundedCardDrawable(cardBg, cardRadius)
            tv?.setTextColor(textColor)
        }
        for ((view, iv) in cardIconViews) {
            view.background = roundedCardDrawable(cardBg, cardRadius)
            iv.imageTintList = ColorStateList.valueOf(textColor)
        }
        for ((view, tv) in roundButtons) {
            view.background =
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(cardBg)
                }
            tv.setTextColor(textColor)
        }
    }

    private fun roundedCardDrawable(
        @ColorInt color: Int,
        radius: Float,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radius
        setColor(color)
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
     * Custom circular 4-quadrant D-Pad with center `选择` button and repeatable directional hold.
     */
    @SuppressLint("ClickableViewAccessibility")
    private class CircularDpadView(
        context: Context,
        private val selectLabel: String,
        private val onDirection: (TextEditController.Direction) -> Unit,
        private val onToggleSelect: () -> Unit,
    ) : View(context) {
        private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val dividerPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = context.dp(1f)
            }
        private val arrowPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                strokeWidth = context.dp(2f)
            }
        private val centerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val centerStrokePaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = context.dp(1f)
            }
        private val centerTextPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                textSize = context.dp(14).toFloat()
            }

        private val arcBounds = RectF()
        private val arrowPath = Path()

        private var selecting = false
        private var wheelColor = LIGHT_CARD_BG
        private var textColor = LIGHT_TEXT
        private var accentColor = LIGHT_ACCENT_BLUE
        private var activeTarget: TextEditController.HitTarget = TextEditController.HitTarget.Outside

        private val repeatRunnable =
            object : Runnable {
                override fun run() {
                    val target = activeTarget
                    if (target is TextEditController.HitTarget.Quadrant) {
                        onDirection(target.direction)
                        postDelayed(this, REPEAT_INTERVAL_MS)
                    }
                }
            }

        fun applyColors(
            @ColorInt wheelBg: Int,
            @ColorInt dividerColor: Int,
            @ColorInt textColor: Int,
            @ColorInt accentBlue: Int,
            @ColorInt pressedSectorBg: Int,
        ) {
            this.wheelColor = wheelBg
            this.textColor = textColor
            this.accentColor = accentBlue
            wheelPaint.color = wheelBg
            dividerPaint.color = dividerColor
            centerStrokePaint.color = dividerColor
            arrowPaint.color = textColor
            pressedPaint.color = pressedSectorBg
            invalidate()
        }

        fun setSelecting(active: Boolean) {
            if (selecting != active) {
                selecting = active
                invalidate()
            }
        }

        fun stopRepeat() {
            removeCallbacks(repeatRunnable)
            activeTarget = TextEditController.HitTarget.Outside
            invalidate()
        }

        override fun onDetachedFromWindow() {
            stopRepeat()
            super.onDetachedFromWindow()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val cx = width / 2f
            val cy = height / 2f
            val outerR = min(width, height) / 2f
            val innerR = outerR * CENTER_RATIO
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hit = TextEditController.classifyDpadHit(event.x - cx, event.y - cy, innerR, outerR)
                    if (hit == TextEditController.HitTarget.Outside) return false
                    InputFeedbackManager.keyPressVibrate(this)
                    activeTarget = hit
                    invalidate()
                    if (hit is TextEditController.HitTarget.Quadrant) {
                        onDirection(hit.direction)
                        removeCallbacks(repeatRunnable)
                        postDelayed(repeatRunnable, REPEAT_INITIAL_DELAY_MS)
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    val prev = activeTarget
                    removeCallbacks(repeatRunnable)
                    activeTarget = TextEditController.HitTarget.Outside
                    invalidate()
                    if (prev == TextEditController.HitTarget.CenterSelect) {
                        onToggleSelect()
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    stopRepeat()
                    return true
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val outerR = min(width, height) / 2f - context.dp(1f)
            if (outerR <= 0f) return
            val innerR = outerR * CENTER_RATIO

            // Outer wheel
            canvas.drawCircle(cx, cy, outerR, wheelPaint)

            // Pressed quadrant sector highlight
            val target = activeTarget
            if (target is TextEditController.HitTarget.Quadrant) {
                arcBounds.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
                val startAngle =
                    when (target.direction) {
                        TextEditController.Direction.RIGHT -> -45f
                        TextEditController.Direction.DOWN -> 45f
                        TextEditController.Direction.LEFT -> 135f
                        TextEditController.Direction.UP -> 225f
                        else -> 0f
                    }
                canvas.drawArc(arcBounds, startAngle, 90f, true, pressedPaint)
            }

            // Center Select circle
            centerFillPaint.color = if (selecting) accentColor else wheelColor
            canvas.drawCircle(cx, cy, innerR, centerFillPaint)
            if (!selecting) {
                canvas.drawCircle(cx, cy, innerR, centerStrokePaint)
            }

            // Center label
            centerTextPaint.color = if (selecting) Color.WHITE else textColor
            centerTextPaint.typeface = if (selecting) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val fm = centerTextPaint.fontMetrics
            val textY = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(selectLabel, cx, textY, centerTextPaint)

            // Directional chevron arrows
            val midR = (outerR + innerR) / 2f
            val sz = context.dp(4.8f)
            drawChevron(canvas, cx, cy - midR, sz, 0) // UP
            drawChevron(canvas, cx, cy + midR, sz, 180) // DOWN
            drawChevron(canvas, cx - midR, cy, sz, 270) // LEFT
            drawChevron(canvas, cx + midR, cy, sz, 90) // RIGHT
        }

        private fun drawChevron(
            canvas: Canvas,
            x: Float,
            y: Float,
            size: Float,
            degrees: Int,
        ) {
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(degrees.toFloat())
            arrowPath.reset()
            arrowPath.moveTo(-size, size * 0.45f)
            arrowPath.lineTo(0f, -size * 0.55f)
            arrowPath.lineTo(size, size * 0.45f)
            canvas.drawPath(arrowPath, arrowPaint)
            canvas.restore()
        }

        companion object {
            private const val CENTER_RATIO = 0.40f
            private const val REPEAT_INITIAL_DELAY_MS = 350L
            private const val REPEAT_INTERVAL_MS = 55L
        }
    }

    companion object {
        private const val LIGHT_CARD_BG = 0xFFFFFFFF.toInt()
        private const val DARK_CARD_BG = 0xFF3A3C42.toInt()
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_DIVIDER = 0xFFDCE0E6.toInt()
        private const val DARK_DIVIDER = 0xFF52555E.toInt()
        private const val LIGHT_ACCENT_BLUE = 0xFF0A59F7.toInt()
        private const val DARK_ACCENT_BLUE = 0xFF3D8BFF.toInt()
    }
}
