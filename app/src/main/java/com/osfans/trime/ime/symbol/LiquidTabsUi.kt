// SPDX-FileCopyrightText: 2015 - 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.ime.symbol

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.chad.library.adapter4.BaseQuickAdapter
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.data.theme.model.LiquidKeyboard
import com.osfans.trime.util.rippleDrawable
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.recyclerview.horizontalLayoutManager

class LiquidTabsUi(
    override val ctx: Context,
    private val scope: ThemeScope,
) : Ui {
    inner class TabUi : Ui {
        override val ctx = this@LiquidTabsUi.ctx

        val text =
            textView {
                textSize = 15f
                isSingleLine = true
                gravity = gravityCenter
                horizontalPadding = dp(12)
            }

        private val underline = View(ctx)

        override val root =
            verticalLayout {
                gravity = Gravity.CENTER_HORIZONTAL
                minimumWidth = dp(48)
                add(text, lParams(wrapContent, 0, weight = 1f))
                add(underline, lParams(dp(26), dp(3)))
            }

        fun setText(str: String) {
            text.text = str
        }

        fun setActive(active: Boolean) {
            val dark = isDarkTheme()
            val accent = if (dark) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
            val inactive = if (dark) DARK_INACTIVE else LIGHT_INACTIVE
            text.setTextColor(if (active) accent else inactive)
            text.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            underline.setBackgroundColor(if (active) accent else Color.TRANSPARENT)
            root.background = rippleDrawable(ColorUtils.setAlphaComponent(accent, 28))
        }
    }

    private var onTabClick: ((Int) -> Unit)? = null

    private class TabUiHolder(
        val ui: TabUi,
    ) : RecyclerView.ViewHolder(ui.root)

    private val adapter by lazy {
        object : BaseQuickAdapter<LiquidKeyboard.Tag, TabUiHolder>() {
            private var selected = -1

            override fun onCreateViewHolder(
                context: Context,
                parent: ViewGroup,
                viewType: Int,
            ) = TabUiHolder(TabUi())

            override fun onBindViewHolder(
                holder: TabUiHolder,
                position: Int,
                item: LiquidKeyboard.Tag?,
            ) {
                holder.ui.apply {
                    setText(item!!.label)
                    setActive(position == selected)
                    root.run {
                        layoutParams = ViewGroup.LayoutParams(wrapContent, matchParent)
                    }
                }
            }

            override fun submitList(list: List<LiquidKeyboard.Tag>?, commitCallback: Runnable?) {
                selected = -1
                super.submitList(list, commitCallback)
            }

            fun activateTab(position: Int) {
                if (position == selected) return
                val prev = selected
                selected = position
                if (prev >= 0) notifyItemChanged(prev)
                notifyItemChanged(position)
            }
        }.apply {
            setOnItemClickListener { _, _, position ->
                onTabClick?.invoke(position)
            }
        }
    }

    override val root =
        recyclerView {
            layoutManager = horizontalLayoutManager()
            adapter = this@LiquidTabsUi.adapter
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
        }

    fun setTags(tags: List<LiquidKeyboard.Tag>) {
        adapter.submitList(tags)
    }

    fun activateTab(index: Int) {
        adapter.activateTab(index)
        root.post { root.scrollToPosition(index) }
    }

    fun setOnTabClickListener(listener: ((Int) -> Unit)? = null) {
        onTabClick = listener
    }

    fun refreshColors() {
        adapter.notifyDataSetChanged()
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
        private const val LIGHT_ACCENT_BLUE = 0xFF0A59F7.toInt()
        private const val DARK_ACCENT_BLUE = 0xFF4D96FF.toInt()
        private const val LIGHT_INACTIVE = 0xFF454952.toInt()
        private const val DARK_INACTIVE = 0xFFB5BAC4.toInt()
    }
}
