// SPDX-FileCopyrightText: 2015 - 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.ime.symbol

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import com.osfans.trime.R
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.keyboard.GestureFrame
import com.osfans.trime.util.rippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.view
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.gravityCenter
import splitties.views.imageResource

/**
 * Xiaoyi-style L3 Symbol Matrix layout:
 * - Left: 4-column flat hairline-bordered grid
 * - Right: Vertical rail (`60dp`) with Lock/Unlock toggle, repeatable `⌫`, and `返回`
 */
@SuppressLint("ViewConstructor")
class LiquidLayout(
    context: Context,
    private val scope: ThemeScope,
    private val onToggleLock: () -> Boolean,
    private val onBackspace: () -> Unit,
    private val onBack: () -> Unit,
) : ConstraintLayout(context) {
    private var locked: Boolean = false

    private val lockIcon: ImageView =
        context.imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageResource = R.drawable.ic_baseline_lock_open_24
            contentDescription = context.getString(R.string.symbol_lock_toggle)
        }

    private val lockCell: GestureFrame =
        GestureFrame(context).apply {
            add(
                lockIcon,
                lParams(dp(22), dp(22)) {
                    gravity = gravityCenter
                },
            )
            onClick = {
                locked = onToggleLock()
                updateLockVisual()
            }
        }

    private val backspaceIcon: ImageView =
        context.imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageResource = R.drawable.ic_baseline_backspace_24
            contentDescription = context.getString(R.string.text_edit_backspace)
        }

    private val backspaceCell: GestureFrame =
        GestureFrame(context).apply {
            isRepeatable = true
            add(
                backspaceIcon,
                lParams(dp(22), dp(22)) {
                    gravity = gravityCenter
                },
            )
            onClick = { onBackspace() }
        }

    private val backText: TextView =
        context.textView {
            text = context.getString(R.string.symbol_back)
            textSize = 15f
            gravity = gravityCenter
            isSingleLine = true
        }

    private val backCell: GestureFrame =
        GestureFrame(context).apply {
            add(backText, lParams(matchParent, matchParent))
            onClick = { onBack() }
        }

    private val rightRail: LinearLayout =
        context.verticalLayout {
            add(lockCell, lParams(matchParent, 0, weight = 1f))
            add(backspaceCell, lParams(matchParent, 0, weight = 1f))
            add(backCell, lParams(matchParent, 0, weight = 1f))
        }

    val recyclerView =
        recyclerView {
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                val h = bottom - top
                if (h > 0) {
                    post { (adapter as? LiquidAdapter)?.setViewportHeight(h) }
                }
            }
        }

    val root =
        view(::FrameLayout) {
            add(recyclerView, lParams(matchParent, matchParent))
        }

    val tabsUi = LiquidTabsUi(context, scope)

    init {
        add(
            root,
            lParams(matchConstraints, matchConstraints) {
                centerVertically()
                startOfParent()
                endToStartOf(rightRail)
            },
        )
        add(
            rightRail,
            lParams(dp(60), matchConstraints) {
                centerVertically()
                startToEndOf(root)
                endOfParent()
            },
        )
        applyRailColors()
    }

    fun setLocked(isLocked: Boolean) {
        locked = isLocked
        updateLockVisual()
    }

    fun refreshColors() {
        applyRailColors()
        tabsUi.refreshColors()
        recyclerView.adapter?.notifyDataSetChanged()
    }

    private fun applyRailColors() {
        val dark = isDarkTheme()
        val railBg = if (dark) DARK_RAIL_BG else LIGHT_RAIL_BG
        val hairline = if (dark) DARK_HAIRLINE else LIGHT_HAIRLINE
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT

        val cellBg = {
            LayerDrawable(
                arrayOf(
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(railBg)
                        setStroke(1, hairline)
                    },
                    rippleDrawable(ColorUtils.setAlphaComponent(textColor, 32)),
                ),
            )
        }
        lockCell.background = cellBg()
        backspaceCell.background = cellBg()
        backCell.background = cellBg()

        backspaceIcon.imageTintList = ColorStateList.valueOf(textColor)
        backText.setTextColor(textColor)
        updateLockVisual()
    }

    private fun updateLockVisual() {
        val dark = isDarkTheme()
        val accent = if (dark) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
        lockIcon.imageResource = if (locked) R.drawable.ic_baseline_lock_24 else R.drawable.ic_baseline_lock_open_24
        lockIcon.imageTintList = ColorStateList.valueOf(if (locked) accent else textColor)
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

    companion object {
        private const val LIGHT_RAIL_BG = 0xFFEBEDF0.toInt()
        private const val DARK_RAIL_BG = 0xFF222428.toInt()
        private const val LIGHT_HAIRLINE = 0xFFE4E6EB.toInt()
        private const val DARK_HAIRLINE = 0xFF3A3D45.toInt()
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_ACCENT_BLUE = 0xFF0A59F7.toInt()
        private const val DARK_ACCENT_BLUE = 0xFF4D96FF.toInt()
    }
}
