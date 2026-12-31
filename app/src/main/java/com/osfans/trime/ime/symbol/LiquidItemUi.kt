/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.symbol

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import androidx.core.graphics.ColorUtils
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.core.AutoScaleTextView
import com.osfans.trime.ime.keyboard.GestureFrame
import com.osfans.trime.util.rippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.setPaddingDp

class LiquidItemUi(
    override val ctx: Context,
    private val scope: ThemeScope,
) : Ui {
    private val theme: Theme get() = scope.theme

    val mainText =
        view(::AutoScaleTextView) {
            isClickable = false
            isFocusable = false
            background = null
            textSize = 18f
            typeface = theme.fonts.key
            setPaddingDp(6, 4, 6, 4)
            setTextColor(scope.colors.keyTextColor)
        }

    private val content =
        constraintLayout {
            add(
                mainText,
                lParams(wrapContent, wrapContent) {
                    centerInParent()
                },
            )
        }

    override val root =
        view(::GestureFrame) {
            add(content, lParams(matchParent, matchParent))
        }

    init {
        refreshColors()
    }

    /** Restyles the flat hairline-bordered cell after a scheme switch. */
    fun refreshColors() {
        val dark = isDarkTheme()
        val cellBg = if (dark) DARK_CELL_BG else LIGHT_CELL_BG
        val hairline = if (dark) DARK_HAIRLINE else LIGHT_HAIRLINE
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT

        mainText.setTextColor(textColor)
        val borderDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(cellBg)
                setStroke(1, hairline)
            }
        val ripple = rippleDrawable(ColorUtils.setAlphaComponent(textColor, 28))
        content.background = LayerDrawable(arrayOf(borderDrawable, ripple))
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
        private const val LIGHT_CELL_BG = 0xFFFFFFFF.toInt()
        private const val DARK_CELL_BG = 0xFF2B2D31.toInt()
        private const val LIGHT_HAIRLINE = 0xFFE4E6EB.toInt()
        private const val DARK_HAIRLINE = 0xFF3A3D45.toInt()
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
    }
}
