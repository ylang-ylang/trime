/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.clipboard

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.View
import androidx.core.graphics.ColorUtils
import com.osfans.trime.R
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.keyboard.GestureFrame
import com.osfans.trime.util.rippleDrawable
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import splitties.views.setPaddingDp

class ClipboardBeanUi(
    override val ctx: Context,
    private val scope: ThemeScope,
) : Ui {
    private val theme: Theme get() = scope.theme

    val textView =
        textView {
            minLines = 1
            maxLines = 3
            textSize = 14.5f
            typeface = theme.fonts.key
            setPaddingDp(14, 12, 22, 12)
            ellipsize = TextUtils.TruncateAt.END
        }

    val pin =
        imageView {
            imageDrawable =
                drawable(R.drawable.ic_baseline_push_pin_24)!!.apply {
                    mutate()
                    alpha = 110
                }
        }

    val layout =
        constraintLayout {
            add(
                textView,
                lParams(matchParent, wrapContent) {
                    centerVertically()
                },
            )
            add(
                pin,
                lParams(dp(14), dp(14)) {
                    topOfParent(dp(8))
                    endOfParent(dp(8))
                },
            )
        }

    override val root =
        GestureFrame(ctx).apply {
            isClickable = true
            minimumHeight = dp(46)
            add(layout, lParams(matchParent, matchParent))
            layoutParams = lParams(matchParent, wrapContent)
        }

    init {
        refreshColors()
    }

    fun setBean(
        text: String,
        pinned: Boolean,
    ) {
        textView.text = text
        pin.visibility = if (pinned) View.VISIBLE else View.GONE
    }

    fun refreshColors() {
        val dark = isDarkTheme()
        val cardBg = if (dark) DARK_CARD_BG else LIGHT_CARD_BG
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
        val pinColor = if (dark) DARK_PIN else LIGHT_PIN

        textView.setTextColor(textColor)
        pin.drawable?.mutate()?.setTint(pinColor)
        val rounded =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = ctx.dp(12).toFloat()
                setColor(cardBg)
            }
        val ripple = rippleDrawable(ColorUtils.setAlphaComponent(textColor, 28))
        root.background = LayerDrawable(arrayOf(rounded, ripple))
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
        private const val LIGHT_CARD_BG = 0xFFFFFFFF.toInt()
        private const val DARK_CARD_BG = 0xFF3A3C42.toInt()
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_PIN = 0xFF6E747E.toInt()
        private const val DARK_PIN = 0xFF9EA4B0.toInt()
    }
}
