/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.clipboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.ImageView
import androidx.core.graphics.ColorUtils
import com.osfans.trime.R
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.core.InputTabLayout
import com.osfans.trime.util.rippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.wrapContent
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.imageResource

class ClipboardTitleUi(override val ctx: Context, private val scope: ThemeScope) : Ui {
    private val theme: Theme get() = scope.theme

    val collapseButton =
        imageView {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            imageResource = R.drawable.ic_baseline_expand_less_24
            contentDescription = ctx.getString(R.string.text_edit_collapse)
        }

    val tabLayout = InputTabLayout(ctx)

    val deleteAllButton =
        textView {
            text = ctx.getString(R.string.clipboard_clear_action)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = gravityCenter
            horizontalPadding = dp(12)
        }

    private val size = theme.style.run { candidateViewHeight + commentHeight }

    override val root =
        constraintLayout {
            add(
                collapseButton,
                lParams(dp(40), dp(size)) {
                    startOfParent(dp(2))
                    centerVertically()
                },
            )
            add(
                tabLayout,
                lParams(wrapContent, dp(size)) {
                    after(collapseButton, dp(4))
                    centerVertically()
                },
            )
            add(
                deleteAllButton,
                lParams(wrapContent, dp(size)) {
                    centerVertically()
                    endOfParent(dp(4))
                },
            )
        }

    init {
        refreshColors()
    }

    fun refreshColors() {
        val dark = isDarkTheme()
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
        val accentBlue = if (dark) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
        val ripple = ColorUtils.setAlphaComponent(textColor, 30)

        collapseButton.imageTintList = ColorStateList.valueOf(textColor)
        collapseButton.background = rippleDrawable(ripple)
        deleteAllButton.setTextColor(accentBlue)
        deleteAllButton.background = rippleDrawable(ColorUtils.setAlphaComponent(accentBlue, 28))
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
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_ACCENT_BLUE = 0xFF0A59F7.toInt()
        private const val DARK_ACCENT_BLUE = 0xFF4D96FF.toInt()
    }
}
