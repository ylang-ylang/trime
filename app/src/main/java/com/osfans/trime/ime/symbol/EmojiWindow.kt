/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.symbol

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.chad.library.adapter4.BaseQuickAdapter
import com.osfans.trime.R
import com.osfans.trime.data.SymbolHistory
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.CommonKeyboardActionListener
import com.osfans.trime.ime.keyboard.GestureFrame
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.util.rippleDrawable
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.gravityCenter
import splitties.views.horizontalPadding
import splitties.views.imageResource
import splitties.views.recyclerview.horizontalLayoutManager

/**
 * Dedicated Xiaoyi-style Emoji & Kaomoji panel, completely separated from Symbol Matrix.
 *
 * - Emoji mode: 8-column crisp emoji grid with categorized sub-tabs (`常用`, `热门`, `表情`, `手势`, `爱心`, `动物`, `食物`, `日常`)
 * - Kaomoji mode: 2-column centered kaomoji grid (`开心`, `卖萌`, `伤心`, `生气`, `惊讶`, `无语`)
 * - Bottom bar: Mode switcher (`😊` Emoji / `(^.^)` 颜文字) + repeatable `⌫` + `返回`
 */
class EmojiWindow(di: DI) : BoardWindow.BarBoardWindow(di) {
    override val showTitle: Boolean = false

    private val service: TrimeInputMethodService by instance()
    private val scope: ThemeScope by instance()
    private val windowManager: BoardWindowManager by instance()
    private val commonKeyboardActionListener: CommonKeyboardActionListener by instance()

    private enum class Mode {
        EMOJI,
        KAOMOJI,
    }

    private data class Category(
        val title: String,
        val items: List<String>,
        val isRecent: Boolean = false,
    )

    private var mode: Mode = Mode.EMOJI
    private var selectedCategoryIndex: Int = 1 // Default to 热门 for instant density
    private val recentHistory = SymbolHistory(64)

    private var viewCreated = false
    private lateinit var gridView: RecyclerView
    private lateinit var emojiModeBtn: ImageView
    private lateinit var kaomojiModeBtn: TextView
    private lateinit var backspaceBtn: GestureFrame
    private lateinit var backspaceIcon: ImageView
    private lateinit var backBtn: TextView
    private lateinit var bottomBar: LinearLayout

    private val subTabAdapter = SubTabAdapter()
    private val itemAdapter = EmojiItemAdapter()

    private val subTabBar: RecyclerView by lazy {
        context.recyclerView {
            layoutManager = horizontalLayoutManager()
            adapter = subTabAdapter
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            setPaddingRelative(dp(4), 0, dp(4), 0)
        }
    }

    private val rootView by lazy { buildRootView() }

    override fun onCreateBarView(): View = subTabBar

    override fun onCreateView(): View {
        val v = rootView
        viewCreated = true
        applyThemeColors()
        switchMode(Mode.EMOJI, defaultIndex = 1)
        return v
    }

    override fun onAttached() {
        recentHistory.load()
        if (viewCreated) {
            refreshCategoryData()
        }
    }

    override fun onDetached() {}

    override fun refreshColors() {
        if (!viewCreated) return
        applyThemeColors()
        subTabAdapter.notifyDataSetChanged()
        itemAdapter.notifyDataSetChanged()
    }

    private fun buildRootView(): View = context.verticalLayout {
        gridView =
            recyclerView {
                setPadding(dp(4), dp(4), dp(4), dp(2))
                clipToPadding = false
                adapter = itemAdapter
            }

        emojiModeBtn =
            imageView {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(10), dp(8), dp(10), dp(8))
                imageResource = R.drawable.ic_baseline_emoji_emotions_24
                contentDescription = context.getString(R.string.emoji_tab_emoji)
                setOnClickListener {
                    if (mode != Mode.EMOJI) {
                        switchMode(Mode.EMOJI, defaultIndex = 1)
                    }
                }
            }

        kaomojiModeBtn =
            textView {
                text = "(^.^)"
                textSize = 14f
                gravity = gravityCenter
                horizontalPadding = dp(12)
                setOnClickListener {
                    if (mode != Mode.KAOMOJI) {
                        switchMode(Mode.KAOMOJI, defaultIndex = 0)
                    }
                }
            }

        backspaceIcon =
            imageView {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                imageResource = R.drawable.ic_baseline_backspace_24
                contentDescription = context.getString(R.string.text_edit_backspace)
            }

        backspaceBtn =
            GestureFrame(context).apply {
                isRepeatable = true
                add(
                    backspaceIcon,
                    lParams(dp(20), dp(20)) {
                        gravity = gravityCenter
                    },
                )
                onClick = {
                    commonKeyboardActionListener.listener.onAction(scope.theme.resolveAction("BackSpace"))
                }
            }

        backBtn =
            textView {
                text = context.getString(R.string.symbol_back)
                textSize = 14.5f
                gravity = gravityCenter
                horizontalPadding = dp(14)
                setOnClickListener {
                    windowManager.attachWindow(KeyboardWindow)
                }
            }

        bottomBar =
            horizontalLayout {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(4), dp(6), dp(6))
                add(emojiModeBtn, lParams(dp(56), dp(36)) { marginEnd = dp(4) })
                add(kaomojiModeBtn, lParams(wrapContent, dp(36)))
                add(View(context), lParams(0, dp(1), weight = 1f))
                add(backspaceBtn, lParams(dp(48), dp(36)) { marginEnd = dp(6) })
                add(backBtn, lParams(dp(62), dp(36)))
            }

        add(gridView, lParams(matchParent, 0, weight = 1f))
        add(bottomBar, lParams(matchParent, dp(46)))
    }

    private fun currentCategories(): List<Category> = when (mode) {
        Mode.EMOJI -> EMOJI_CATEGORIES
        Mode.KAOMOJI -> KAOMOJI_CATEGORIES
    }

    private fun switchMode(
        newMode: Mode,
        defaultIndex: Int,
    ) {
        mode = newMode
        val cats = currentCategories()
        selectedCategoryIndex = defaultIndex.coerceIn(0, cats.lastIndex)
        gridView.layoutManager = GridLayoutManager(context, if (mode == Mode.EMOJI) 8 else 2)
        subTabAdapter.submitList(cats.map { it.title })
        subTabAdapter.setSelected(selectedCategoryIndex)
        updateModeButtonsStyle()
        refreshCategoryData()
    }

    private fun selectCategory(index: Int) {
        val cats = currentCategories()
        if (index !in cats.indices) return
        selectedCategoryIndex = index
        subTabAdapter.setSelected(index)
        refreshCategoryData()
    }

    private fun refreshCategoryData() {
        val cats = currentCategories()
        val cat = cats.getOrNull(selectedCategoryIndex) ?: return
        val items =
            if (cat.isRecent) {
                recentHistory.load()
                val recent = recentHistory.toOrderedList()
                if (recent.isNotEmpty()) recent else cat.items
            } else {
                cat.items
            }
        itemAdapter.setMode(mode)
        itemAdapter.submitList(items)
        gridView.scrollToPosition(0)
    }

    private fun applyThemeColors() {
        val dark = isDarkTheme()
        val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
        val secondaryColor = if (dark) DARK_SECONDARY else LIGHT_SECONDARY
        val pillBg = if (dark) DARK_PILL_BG else LIGHT_PILL_BG
        val ripple = ColorUtils.setAlphaComponent(textColor, 32)

        emojiModeBtn.background = rippleDrawable(ripple)
        kaomojiModeBtn.background = rippleDrawable(ripple)
        backspaceIcon.imageTintList = ColorStateList.valueOf(textColor)
        backspaceBtn.background = roundedPill(pillBg, context.dp(8).toFloat())
        backBtn.setTextColor(textColor)
        backBtn.background = roundedPill(pillBg, context.dp(8).toFloat())
        updateModeButtonsStyle(secondaryColor)
    }

    private fun updateModeButtonsStyle(inactiveColor: Int = if (isDarkTheme()) DARK_SECONDARY else LIGHT_SECONDARY) {
        val accent = if (isDarkTheme()) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
        emojiModeBtn.imageTintList = ColorStateList.valueOf(if (mode == Mode.EMOJI) accent else inactiveColor)
        kaomojiModeBtn.setTextColor(if (mode == Mode.KAOMOJI) accent else inactiveColor)
        kaomojiModeBtn.typeface = if (mode == Mode.KAOMOJI) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun roundedPill(
        color: Int,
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

    private inner class SubTabAdapter : BaseQuickAdapter<String, SubTabAdapter.VH>() {
        private var selectedIndex = 0

        inner class VH(
            val container: LinearLayout,
            val label: TextView,
            val indicator: View,
        ) : RecyclerView.ViewHolder(container)

        fun setSelected(index: Int) {
            val prev = selectedIndex
            selectedIndex = index
            if (prev != index) {
                notifyItemChanged(prev)
                notifyItemChanged(index)
            }
        }

        override fun onCreateViewHolder(
            context: Context,
            parent: ViewGroup,
            viewType: Int,
        ): VH {
            val label =
                context.textView {
                    textSize = 14.5f
                    gravity = gravityCenter
                    horizontalPadding = dp(12)
                    isSingleLine = true
                }
            val indicator = View(context)
            val container =
                context.verticalLayout {
                    gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = ViewGroup.LayoutParams(wrapContent, matchParent)
                    add(label, lParams(wrapContent, 0, weight = 1f))
                    add(indicator, lParams(dp(24), dp(3)))
                }
            return VH(container, label, indicator)
        }

        override fun onBindViewHolder(
            holder: VH,
            position: Int,
            item: String?,
        ) {
            val active = position == selectedIndex
            val dark = isDarkTheme()
            val accent = if (dark) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
            val inactive = if (dark) DARK_SECONDARY else LIGHT_SECONDARY
            holder.label.text = item.orEmpty()
            holder.label.setTextColor(if (active) accent else inactive)
            holder.label.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            holder.indicator.setBackgroundColor(if (active) accent else Color.TRANSPARENT)
            holder.container.setOnClickListener {
                selectCategory(position)
            }
        }
    }

    private inner class EmojiItemAdapter : BaseQuickAdapter<String, EmojiItemAdapter.VH>() {
        private var currentMode: Mode = Mode.EMOJI

        inner class VH(val textView: TextView) : RecyclerView.ViewHolder(textView)

        fun setMode(newMode: Mode) {
            currentMode = newMode
        }

        override fun onCreateViewHolder(
            context: Context,
            parent: ViewGroup,
            viewType: Int,
        ): VH {
            val tv =
                context.textView {
                    gravity = gravityCenter
                    isSingleLine = true
                    layoutParams = ViewGroup.LayoutParams(matchParent, dp(42))
                }
            return VH(tv)
        }

        override fun onBindViewHolder(
            holder: VH,
            position: Int,
            item: String?,
        ) {
            val text = item ?: return
            val dark = isDarkTheme()
            val textColor = if (dark) DARK_TEXT else LIGHT_TEXT
            holder.textView.text = text
            holder.textView.textSize = if (currentMode == Mode.EMOJI) 24f else 15f
            holder.textView.setTextColor(textColor)
            holder.textView.background = rippleDrawable(ColorUtils.setAlphaComponent(textColor, 28))
            holder.textView.setOnClickListener {
                service.commitText(text)
                recentHistory.insert(text)
                recentHistory.save()
            }
        }
    }

    companion object {
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_SECONDARY = 0xFF6E747E.toInt()
        private const val DARK_SECONDARY = 0xFF9EA4B0.toInt()
        private const val LIGHT_PILL_BG = 0xFFD8DDE4.toInt()
        private const val DARK_PILL_BG = 0xFF33353A.toInt()
        private const val LIGHT_ACCENT_BLUE = 0xFF0A59F7.toInt()
        private const val DARK_ACCENT_BLUE = 0xFF3D8BFF.toInt()

        private val EMOJI_CATEGORIES =
            listOf(
                Category(
                    title = "常用",
                    items = listOf("😂", "😅", "🥹", "👍", "🙏", "❤️", "🔥", "🎉", "😭", "🤔", "👌", "😊", "😎", "🥳", "🤝", "💯"),
                    isRecent = true,
                ),
                Category(
                    title = "热门",
                    items =
                    listOf(
                        "😂", "😅", "😡", "🤭", "😘", "😭", "🙃", "🫠",
                        "👌", "🙏", "💪", "👍", "👏", "✌️", "👊", "🤝",
                        "❤️", "💔", "💕", "💖", "💋", "🌹", "🥀", "🔥",
                        "🎉", "✨", "💯", "👀", "🤔", "🥹", "😎", "🥳",
                        "🙈", "🙉", "🙊", "🐶", "🐱", "🐼", "☕", "🍺",
                    ),
                ),
                Category(
                    title = "表情",
                    items =
                    listOf(
                        "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
                        "🙂", "🙃", "🫠", "😉", "😊", "😇", "🥰", "😍",
                        "🤩", "😘", "😗", "😚", "😙", "🥲", "😋", "😛",
                        "😜", "🤪", "😝", "🤑", "🤗", "🤭", "🫢", "🫣",
                        "🤫", "🤔", "🫡", "🤐", "🤨", "😐", "😑", "😶",
                        "😏", "😒", "🙄", "😬", "🤥", "😌", "😔", "😪",
                        "🤤", "😴", "😷", "🤒", "🤕", "🤢", "🤮", "🤧",
                        "🥵", "🥶", "🥴", "😵", "🤯", "🤠", "🥳", "🥸",
                        "😎", "🤓", "🧐", "😕", "🫤", "😟", "🙁", "☹️",
                        "😮", "😯", "😲", "😳", "🥺", "🥹", "😦", "😧",
                        "😨", "😰", "😥", "😢", "😭", "😱", "😖", "😣",
                        "😞", "😓", "😩", "😫", "🥱", "😤", "😡", "😠",
                    ),
                ),
                Category(
                    title = "手势",
                    items =
                    listOf(
                        "👋", "🤚", "🖐️", "✋", "🖖", "👌", "🤌", "🤏",
                        "✌️", "🤞", "🫰", "🤟", "🤘", "🤙", "👈", "👉",
                        "👆", "🖕", "👇", "☝️", "🫵", "👍", "👎", "✊",
                        "👊", "🤛", "🤜", "👏", "🙌", "🫶", "👐", "🤲",
                        "🤝", "🙏", "✍️", "💅", "🤳", "💪", "👀", "🧠",
                    ),
                ),
                Category(
                    title = "爱心",
                    items =
                    listOf(
                        "❤️", "🧡", "💛", "💚", "💙", "💜", "🤎", "🖤",
                        "🤍", "💔", "❤️‍🔥", "❤️‍🩹", "❣️", "💕", "💞", "💓",
                        "💗", "💖", "💘", "💝", "💟", "💌", "💋", "💯",
                        "💢", "💥", "💫", "💦", "💨", "💤", "✨", "⭐",
                    ),
                ),
                Category(
                    title = "动物",
                    items =
                    listOf(
                        "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
                        "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵", "🙈",
                        "🙉", "🙊", "🐔", "🐧", "🐦", "🐤", "🦆", "🦅",
                        "🦉", "🐴", "🦄", "🐝", "🦋", "🐌", "🐞", "🐢",
                        "🐍", "🦖", "🐳", "🐬", "🐟", "🐙", "🌸", "🍀",
                    ),
                ),
                Category(
                    title = "食物",
                    items =
                    listOf(
                        "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓",
                        "🫐", "🍒", "🍑", "🥭", "🍍", "🥥", "🥝", "🍅",
                        "🥑", "🌽", "🌶️", "🥔", "🥐", "🍞", "🧀", "🥚",
                        "🍗", "🍔", "🍟", "🍕", "🌮", "🍜", "🍣", "🥟",
                        "🍦", "🍩", "🍪", "🎂", "🍰", "🍫", "☕", "🍵",
                        "🧋", "🍺", "🍻", "🥂", "🍷", "🍹", "🥤", "🍾",
                    ),
                ),
                Category(
                    title = "日常",
                    items =
                    listOf(
                        "🎉", "🎊", "🎈", "🎁", "🏆", "🥇", "⚽", "🏀",
                        "🎮", "🎧", "🎤", "🎬", "📷", "📱", "💻", "⌨️",
                        "🚀", "✈️", "🚗", "🚄", "🏠", "🌍", "☀️", "🌙",
                        "⛈️", "🌈", "❄️", "🔥", "💡", "📌", "✅", "❌",
                    ),
                ),
            )

        private val KAOMOJI_CATEGORIES =
            listOf(
                Category(
                    title = "开心",
                    items =
                    listOf(
                        "(^.^)", "(^~^)", "(´∀`)", "( ^ v ^ )",
                        "( ・∀・ )", "“ψ( `∇´)ψ", "(> y <)", "(⌒▽⌒)",
                        "(•´∀`•)", "(≧▽≦)/", "*^_^*", "٩(๑^o^๑)۶",
                        "╰(*´︶`*)╯", "✧*｡٩(ˊωˋ*)و✧*｡", "o(￣▽￣)o", "ヾ(≧▽≦*)o",
                    ),
                ),
                Category(
                    title = "卖萌",
                    items =
                    listOf(
                        "(｡･ω･｡)ﾉ♡", "(๑• . •๑)", "(=^▽^=)", "(*^ω^*)",
                        "(*/ω＼*)", "(๑°3°๑)", "♡＾▽＾♡", "(☆_☆)",
                        "～(^з^)-☆", "(´∀｀)♡", "ლ(´ڡ`ლ)", "QwQ",
                        "(*╹▽╹*)", "(●'◡'●)", "(๑´ㅂ`๑)", "(✿◡‿◡)",
                    ),
                ),
                Category(
                    title = "伤心",
                    items =
                    listOf(
                        "(ToT)", "T_T", "(╥﹏╥)", "ಥ_ಥ",
                        "(｡•́︿•̀｡)", "(＞﹏＜)", "〒▽〒", "π_π",
                        "(つд⊂)", "╯﹏╰", "(´;︵;`)", "QAQ",
                        "┗( T﹏T )┛", "( •̥́ ˍ •̀ू )", "(｡•́_•̀｡)", "o(╥﹏╥)o",
                    ),
                ),
                Category(
                    title = "生气",
                    items =
                    listOf(
                        "(▼皿▼#)", "╰_╯", "(╬▔皿▔)╯", "ヽ(`Д´)ﾉ",
                        "(-`ェ´-)", "（╯‵□′）╯︵┴─┴", "<(｀^´)>", "(*￣︿￣)",
                        "(怒｀Д´怒)", "٩(๑`^´๑)۶", "(;｀O´)o", "ψ(｀∇´)ψ",
                    ),
                ),
                Category(
                    title = "惊讶",
                    items =
                    listOf(
                        "Σ( ° △ °|||)", "⊙_⊙", "Σ(っ °Д °;)っ", "!!!∑(°Д°ノ)ノ",
                        "(ﾟДﾟ≡ﾟдﾟ)!?", "⊙▽⊙", "(°ー°〃)", "o_O",
                        "Σ⊙▃⊙川", "┌(。Д。)┐", "╭(°A°`)╮", "(⊙x⊙;)",
                    ),
                ),
                Category(
                    title = "无语",
                    items =
                    listOf(
                        "=_=", "╮(╯_╰)╭", "_(:з」∠)_", "눈_눈",
                        "(ー_ー)!!", "(；一_一)", "-_-||", "┐(￣ー￣)┌",
                        "←_←", "→_→", "╮(╯▽╰)╭", "ㄟ( ▔, ▔ )ㄏ",
                    ),
                ),
            )
    }
}
