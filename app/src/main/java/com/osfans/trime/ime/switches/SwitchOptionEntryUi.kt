/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.switches

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.icu.text.BreakIterator
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.graphics.ColorUtils
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.core.AutoScaleTextView
import com.osfans.trime.ime.keyboard.GestureFrame
import com.osfans.trime.util.rippleDrawable
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.imageDrawable

/**
 * Xiaoyi-style rounded square tile card for the L2 Toolbox (`SwitchOptionWindow`).
 * Renders icon + concise label together inside a clean rounded card (`#FFFFFF` light / `#3A3C42` dark).
 */
class SwitchOptionEntryUi(
    override val ctx: Context,
    private val scope: ThemeScope,
) : Ui {
    val icon =
        imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }

    val textIcon =
        view(::AutoScaleTextView) {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            gravity = gravityCenter
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                typeface = Typeface.create(typeface, 600, false)
            } else {
                setTypeface(typeface, Typeface.BOLD)
            }
        }

    val label =
        textView {
            textSize = 11.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = gravityCenter
        }

    private val card =
        verticalLayout {
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            add(icon, lParams(dp(24), dp(24)))
            add(textIcon, lParams(dp(26), dp(24)))
            add(
                label,
                lParams(matchParent, wrapContent) {
                    topMargin = dp(6)
                },
            )
        }

    override val root =
        object : GestureFrame(ctx) {
            init {
                add(
                    card,
                    LayoutParams(dp(72), dp(72)).apply {
                        gravity = Gravity.CENTER
                    },
                )
                layoutParams = ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, dp(84))
            }
        }

    init {
        refreshColors()
    }

    fun refreshColors() {
        val dark = isDarkTheme()
        val cardBg = if (dark) DARK_CARD_BG else LIGHT_CARD_BG
        val primaryText = if (dark) DARK_TEXT else LIGHT_TEXT
        val secondaryText = if (dark) DARK_LABEL else LIGHT_LABEL

        val rounded =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = ctx.dp(12).toFloat()
                setColor(cardBg)
            }
        val ripple = rippleDrawable(ColorUtils.setAlphaComponent(primaryText, 30))
        card.background = LayerDrawable(arrayOf(rounded, ripple))
        label.setTextColor(secondaryText)
        textIcon.setTextColor(primaryText)
        icon.drawable?.mutate()?.setTint(primaryText)
    }

    fun setEntry(entry: SwitchOptionEntry) {
        val primaryText = if (isDarkTheme()) DARK_TEXT else LIGHT_TEXT
        if (entry.icon != 0) {
            icon.visibility = View.VISIBLE
            textIcon.visibility = View.GONE
            icon.imageDrawable = ctx.drawable(entry.icon)!!.apply {
                mutate()
                setTint(primaryText)
            }
        } else {
            icon.visibility = View.GONE
            textIcon.visibility = View.VISIBLE
            textIcon.text = getFirstCharacter(entry.label)
            textIcon.setTextColor(primaryText)
        }
        label.text = entry.label
    }

    private fun getFirstCharacter(s: String): String {
        if (s.isEmpty()) return ""
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val iterator = BreakIterator.getCharacterInstance()
            iterator.setText(s)
            s.substring(iterator.first(), iterator.next())
        } else {
            s.substring(0, s.offsetByCodePoints(0, 1))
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

    companion object {
        private const val LIGHT_CARD_BG = 0xFFFFFFFF.toInt()
        private const val DARK_CARD_BG = 0xFF3A3C42.toInt()
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_LABEL = 0xFF454952.toInt()
        private const val DARK_LABEL = 0xFFC5CAD3.toInt()
    }
}
