/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.symbol

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.chad.library.adapter4.BaseQuickAdapter
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.data.theme.model.LiquidKeyboard
import com.osfans.trime.ime.core.AutoScaleTextView
import splitties.dimensions.dp
import splitties.views.gravityCenter

class LiquidAdapter(
    private val scope: ThemeScope,
    private val onItemClick: LiquidKeyboard.KeyItem.(Int) -> Unit,
) : BaseQuickAdapter<LiquidKeyboard.KeyItem, LiquidAdapter.ViewHolder>() {
    inner class ViewHolder(
        val ui: LiquidItemUi,
    ) : RecyclerView.ViewHolder(ui.root)

    private var viewportHeightPx: Int = 0

    fun setViewportHeight(heightPx: Int) {
        if (heightPx <= 0 || heightPx == viewportHeightPx) return
        viewportHeightPx = heightPx
        notifyDataSetChanged()
    }

    private fun computeRowHeight(
        context: Context,
        fallbackParentHeight: Int,
    ): Int {
        val h = if (viewportHeightPx > 0) viewportHeightPx else fallbackParentHeight
        return if (h > 0) {
            (h / VISIBLE_ROWS).coerceAtLeast(context.dp(44))
        } else {
            context.dp(50)
        }
    }

    override fun onCreateViewHolder(
        context: Context,
        parent: ViewGroup,
        viewType: Int,
    ): ViewHolder {
        val ui = LiquidItemUi(context, scope)
        val rowHeight = computeRowHeight(context, parent.height)
        ui.root.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)
        ui.mainText.apply {
            scaleMode = AutoScaleTextView.Mode.Horizontal
            gravity = gravityCenter
        }
        return ViewHolder(ui)
    }

    override fun onBindViewHolder(
        holder: ViewHolder,
        position: Int,
        item: LiquidKeyboard.KeyItem?,
    ) {
        item ?: return
        val parentHeight = (holder.ui.root.parent as? ViewGroup)?.height ?: 0
        val targetHeight = computeRowHeight(holder.ui.ctx, parentHeight)
        if (holder.ui.root.layoutParams.height != targetHeight) {
            holder.ui.root.layoutParams =
                holder.ui.root.layoutParams.apply {
                    height = targetHeight
                }
        }
        holder.ui.refreshColors()
        holder.ui.mainText.text = item.text
        holder.ui.root.setOnClickListener {
            onItemClick.invoke(item, position)
        }
    }

    companion object {
        private const val VISIBLE_ROWS = 4
    }
}
