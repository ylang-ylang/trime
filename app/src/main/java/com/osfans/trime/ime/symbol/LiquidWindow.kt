/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.symbol

import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.daemon.launchOnReady
import com.osfans.trime.data.SymbolHistory
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.data.theme.model.LiquidKeyboard
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.CommonKeyboardActionListener
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.ime.window.ResidentWindow
import org.kodein.di.DI
import org.kodein.di.instance

/**
 * Xiaoyi-style L3 Full Category Symbol Matrix (`常用`, `中文`, `英文`, `网址`, `数学`, `序号`, `特殊`,
 * `单位`, `拼音`, `音标`, `希腊`, `日文`) with a 4-column flat hairline grid and right vertical rail
 * (Lock/Unlock toggle, Backspace, Back).
 */
class LiquidWindow(di: DI) :
    BoardWindow.BarBoardWindow(di),
    ResidentWindow {
    override val showTitle = false

    private val service: TrimeInputMethodService by instance()
    private val rime: RimeSession by instance()
    private val scope: ThemeScope by instance()
    private val windowManager: BoardWindowManager by instance()
    private val keyboardWindow: KeyboardWindow by instance()
    private val commonKeyboardActionListener: CommonKeyboardActionListener by instance()

    private lateinit var liquidLayout: LiquidLayout
    private val symbolHistory = SymbolHistory(180)
    var currentDataType: LiquidKeyboard.DataType = LiquidKeyboard.DataType.SINGLE
        private set

    /**
     * When unlocked (default), inserting a symbol automatically returns to [KeyboardWindow].
     * When locked, stays in Symbol Matrix for continuous multi-symbol insertion.
     */
    private var isLocked: Boolean = false

    private val adapter by lazy {
        LiquidAdapter(scope) {
            when (currentDataType) {
                LiquidKeyboard.DataType.SYMBOL -> triggerSymbolInput(this.altText)

                LiquidKeyboard.DataType.TABS -> {
                    val realPosition =
                        scope.theme.liquidKeyboard
                            .getTagList()
                            .indexOfFirst { it.label == this.text }
                    if (realPosition >= 0) {
                        setDataByIndex(realPosition)
                    }
                }

                else -> {
                    service.commitText(this.text)
                    if (currentDataType != LiquidKeyboard.DataType.HISTORY) {
                        symbolHistory.insert(this.text)
                        symbolHistory.save()
                    }
                    if (!isLocked) {
                        keyboardWindow.returnToTypingKeyboardIfSymbol()
                        windowManager.attachWindow(KeyboardWindow)
                    }
                }
            }
        }
    }

    private val gridLayoutManager by lazy {
        GridLayoutManager(context, GRID_SPAN_COUNT)
    }

    companion object : ResidentWindow.Key {
        private const val GRID_SPAN_COUNT = 4
        private val DEFAULT_FREQUENT_SYMBOLS =
            listOf(
                "，", "。", "？", "！",
                "、", "：", "；", "“",
                "”", "（", "）", "……",
                "——", "～", "@", "·",
                "-", "/", ".", "#",
            )
    }

    override val key: ResidentWindow.Key
        get() = LiquidWindow

    override fun onCreateView(): View = LiquidLayout(
        context = context,
        scope = scope,
        onToggleLock = {
            isLocked = !isLocked
            isLocked
        },
        onBackspace = {
            commonKeyboardActionListener.listener.onAction(scope.theme.resolveAction("BackSpace"))
        },
        onBack = {
            windowManager.attachWindow(KeyboardWindow)
        },
    ).apply {
        liquidLayout = this
        tabsUi.apply {
            setTags(scope.theme.liquidKeyboard.getTagList())
            setOnTabClickListener { i ->
                setDataByIndex(i)
            }
        }
        recyclerView.apply {
            layoutManager = gridLayoutManager
            this.adapter = this@LiquidWindow.adapter
        }
    }

    override fun onCreateBarView() = liquidLayout.tabsUi.root

    override fun onAttached() {
        isLocked = false
        if (::liquidLayout.isInitialized) {
            liquidLayout.setLocked(false)
        }
    }

    override fun onDetached() {}

    override fun refreshColors() {
        if (::liquidLayout.isInitialized) liquidLayout.refreshColors()
    }

    fun setDataByIndex(i: Int) {
        val tags = scope.theme.liquidKeyboard.getTagList()
        if (tags.isEmpty()) return
        val safeIndex = i.coerceIn(0, tags.lastIndex)
        val tag = tags[safeIndex]
        currentDataType = tag.type
        liquidLayout.tabsUi.activateTab(safeIndex)
        when (tag.type) {
            LiquidKeyboard.DataType.HISTORY -> {
                symbolHistory.load()
                val recent = symbolHistory.toOrderedList()
                val combined =
                    if (recent.isNotEmpty()) {
                        recent
                    } else {
                        DEFAULT_FREQUENT_SYMBOLS
                    }
                submitData(combined.map { LiquidKeyboard.KeyItem(it) })
            }

            else -> {
                val data = scope.theme.liquidKeyboard.getDataByIndex(safeIndex)
                submitData(data)
            }
        }
        liquidLayout.recyclerView.scrollToPosition(0)
    }

    private fun submitData(data: List<LiquidKeyboard.KeyItem>) {
        adapter.submitList(data)
    }

    private fun triggerSymbolInput(symbol: String) {
        rime.launchOnReady {
            val (isAsciiMode, isAsciiPunch) = it.statusCached.run { isAsciiMode to isAsciiPunct }
            if (isAsciiMode) it.setRuntimeOption("ascii_mode", false)
            if (isAsciiPunch) it.setRuntimeOption("ascii_punct", false)
            it.clearComposition()
            it.simulateKeySequence(symbol)
            if (isAsciiPunch) it.setRuntimeOption("ascii_punct", true)
            if (!isLocked) {
                ContextCompat.getMainExecutor(service).execute {
                    keyboardWindow.returnToTypingKeyboardIfSymbol()
                    windowManager.attachWindow(KeyboardWindow)
                }
            }
        }
    }
}
