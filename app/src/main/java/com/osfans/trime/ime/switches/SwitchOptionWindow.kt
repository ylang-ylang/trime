/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.switches

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.R
import com.osfans.trime.core.RimeApi
import com.osfans.trime.core.RimeConfig
import com.osfans.trime.core.RimeMessage
import com.osfans.trime.core.SchemaItem
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.daemon.launchOnReady
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.broadcast.InputBroadcastReceiver
import com.osfans.trime.ime.clipboard.ClipboardWindow
import com.osfans.trime.ime.core.InputView
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.dialog.EnabledSchemaPickerDialog
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.symbol.EmojiWindow
import com.osfans.trime.ime.textedit.TextEditWindow
import com.osfans.trime.ime.voice.VoiceInputDelegate
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.ui.main.settings.ThemePickerDialog
import com.osfans.trime.util.AppUtils
import com.osfans.trime.util.rippleDrawable
import kotlinx.coroutines.launch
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
import splitties.views.recyclerview.gridLayoutManager

/**
 * Xiaoyi-style L2 Toolbox panel with categorized tabs (`常用` rounded tile cards + `开关` Rime switches).
 */
class SwitchOptionWindow(di: DI) :
    BoardWindow.BarBoardWindow(di),
    InputBroadcastReceiver {
    override val showTitle: Boolean = false

    private val service: TrimeInputMethodService by instance()
    private val rime: RimeSession by instance()
    private val inputView: InputView by instance()
    private val windowManager: BoardWindowManager by instance()
    private val voiceInput: VoiceInputDelegate by instance()
    private val scope: ThemeScope by instance()

    private enum class Tab {
        GENERAL,
        SWITCHES,
    }

    private var activeTab: Tab = Tab.GENERAL
    private var cachedSwitchEntries: List<SwitchOptionEntry> = emptyList()

    private val staticEntries by lazy {
        listOf(
            SwitchOptionEntry.Static(
                context.getString(R.string.text_edit_title),
                R.drawable.ic_baseline_text_fields_24,
                SwitchOptionEntry.Static.Type.TextEdit,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.clipboard),
                R.drawable.ic_clipboard_24,
                SwitchOptionEntry.Static.Type.Clipboard,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.emoji_tab_emoji),
                R.drawable.ic_baseline_emoji_emotions_24,
                SwitchOptionEntry.Static.Type.Emoji,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.keyboard_resize_title),
                R.drawable.ic_baseline_height_24,
                SwitchOptionEntry.Static.Type.KeyboardResize,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.voice_input),
                R.drawable.ic_baseline_mic_24,
                SwitchOptionEntry.Static.Type.VoiceInput,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.toolbox_theme_color),
                R.drawable.ic_baseline_color_lens_24,
                SwitchOptionEntry.Static.Type.ThemeList,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.app_update_short),
                R.drawable.ic_baseline_system_update_24,
                SwitchOptionEntry.Static.Type.AppUpdate,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.toolbox_all_settings),
                R.drawable.ic_baseline_settings_24,
                SwitchOptionEntry.Static.Type.Settings,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.schemata),
                R.drawable.ic_round_view_list_24,
                SwitchOptionEntry.Static.Type.SchemaList,
            ),
            SwitchOptionEntry.Static(
                context.getString(R.string.update_config),
                R.drawable.ic_baseline_sync_24,
                SwitchOptionEntry.Static.Type.UpdateConfig,
            ),
        )
    }

    var popupMenu: PopupMenu? = null

    private val saveOptions by lazy {
        RimeConfig.openConfig("default").use {
            it.getList("switcher/save_options", RimeConfig::getString).toSet()
        }
    }

    private suspend fun RimeApi.applyOption(option: String, value: Boolean) {
        setRuntimeOption(option, value)
        if (option in saveOptions) {
            RimeConfig.openUserConfig("user").use {
                it.setBool("var/option/$option", value)
            }
        }
    }

    private fun showDialog(builder: suspend (RimeApi) -> Dialog) {
        rime.launchOnReady { api ->
            service.lifecycleScope.launch {
                service.showDialog(builder(api))
            }
        }
    }

    private val adapter: SwitchOptionAdapter by lazy {
        object : SwitchOptionAdapter() {
            override val scope: ThemeScope = this@SwitchOptionWindow.scope

            override fun onItemClick(
                view: View,
                entry: SwitchOptionEntry,
            ) {
                when (entry) {
                    is SwitchOptionEntry.Static -> when (entry.type) {
                        SwitchOptionEntry.Static.Type.TextEdit ->
                            windowManager.attachWindow(TextEditWindow(di))

                        SwitchOptionEntry.Static.Type.Clipboard ->
                            windowManager.attachWindow(ClipboardWindow(di))

                        SwitchOptionEntry.Static.Type.Emoji ->
                            windowManager.attachWindow(EmojiWindow(di))

                        SwitchOptionEntry.Static.Type.KeyboardResize -> {
                            windowManager.attachWindow(KeyboardWindow)
                            inputView.showKeyboardResizeOverlay()
                        }

                        SwitchOptionEntry.Static.Type.VoiceInput ->
                            voiceInput.triggerVoiceInput()

                        SwitchOptionEntry.Static.Type.ThemeList -> showDialog { r ->
                            ThemePickerDialog.build(service.lifecycleScope, context) {
                                r.commitComposition()
                            }
                        }

                        SwitchOptionEntry.Static.Type.AppUpdate ->
                            AppUtils.launchMainToAppUpdate(context)

                        SwitchOptionEntry.Static.Type.Settings ->
                            AppUtils.launchMainActivity(context)

                        SwitchOptionEntry.Static.Type.SchemaList -> showDialog { r ->
                            EnabledSchemaPickerDialog.build(r, service.lifecycleScope, context) {
                                setNegativeButton(R.string.enable_schemata) { _, _ ->
                                    AppUtils.launchMainToSchemaList(context)
                                }
                            }
                        }

                        SwitchOptionEntry.Static.Type.UpdateConfig -> rime.launchOnReady { r ->
                            r.updateConfig()
                            service.lifecycleScope.launch {
                                Toast.makeText(service, R.string.done, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }

                    is SwitchOptionEntry.Custom -> {
                        val options = entry.switch.options
                        if (options.isEmpty()) {
                            rime.launchOnReady {
                                val oldValue = it.getRuntimeOption(entry.switch.name)
                                it.applyOption(entry.switch.name, !oldValue)
                            }
                        } else {
                            val popup = PopupMenu(context, view)
                            val menu = popup.menu
                            entry.switch.states.forEachIndexed { i, state ->
                                menu.add(0, 0, 0, state).apply {
                                    setOnMenuItemClickListener {
                                        rime.launchOnReady {
                                            options.forEachIndexed { j, option ->
                                                it.applyOption(option, i == j)
                                            }
                                        }
                                        true
                                    }
                                }
                            }
                            popupMenu?.dismiss()
                            popupMenu = popup
                            popup.show()
                        }
                    }
                }
            }
        }
    }

    private lateinit var collapseButton: ImageView
    private lateinit var settingsButton: ImageView
    private lateinit var generalTabLabel: TextView
    private lateinit var generalTabIndicator: View
    private lateinit var switchesTabLabel: TextView
    private lateinit var switchesTabIndicator: View

    private val barExternalView by lazy {
        context.horizontalLayout {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(4), 0, dp(4), 0)

            collapseButton =
                imageView {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    imageResource = R.drawable.ic_baseline_expand_less_24
                    contentDescription = context.getString(R.string.text_edit_collapse)
                    setOnClickListener { windowManager.attachWindow(KeyboardWindow) }
                }

            val generalTab =
                buildTabItem(context.getString(R.string.toolbox_tab_general)) {
                    selectTab(Tab.GENERAL)
                }.also { (label, indicator) ->
                    generalTabLabel = label
                    generalTabIndicator = indicator
                }.third

            val switchesTab =
                buildTabItem(context.getString(R.string.toolbox_tab_switches)) {
                    selectTab(Tab.SWITCHES)
                }.also { (label, indicator) ->
                    switchesTabLabel = label
                    switchesTabIndicator = indicator
                }.third

            settingsButton =
                imageView {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    imageResource = R.drawable.ic_baseline_settings_24
                    contentDescription = context.getString(R.string.toolbox_all_settings)
                    setOnClickListener { AppUtils.launchMainActivity(context) }
                }

            val tabsContainer =
                horizontalLayout {
                    gravity = Gravity.CENTER
                    add(generalTab, lParams(wrapContent, matchParent) { marginEnd = dp(20) })
                    add(switchesTab, lParams(wrapContent, matchParent))
                }

            add(collapseButton, lParams(dp(40), matchParent))
            add(tabsContainer, lParams(0, matchParent, weight = 1f))
            add(settingsButton, lParams(dp(40), matchParent))
        }
    }

    private fun buildTabItem(
        title: String,
        onClick: () -> Unit,
    ): Triple<TextView, View, LinearLayout> {
        val label =
            context.textView {
                text = title
                textSize = 15f
                gravity = gravityCenter
                horizontalPadding = dp(10)
                isSingleLine = true
            }
        val indicator = View(context)
        val container =
            context.verticalLayout {
                gravity = Gravity.CENTER_HORIZONTAL
                add(label, lParams(wrapContent, 0, weight = 1f))
                add(indicator, lParams(dp(30), dp(3)))
                setOnClickListener { onClick() }
            }
        return Triple(label, indicator, container)
    }

    val view by lazy {
        context.recyclerView {
            layoutManager = gridLayoutManager(4)
            setPadding(dp(8), dp(6), dp(8), dp(8))
            clipToPadding = false
            adapter = this@SwitchOptionWindow.adapter
        }
    }

    private fun selectTab(tab: Tab) {
        activeTab = tab
        updateHeaderStyles()
        submitActiveList()
    }

    private fun submitActiveList() {
        val list =
            when (activeTab) {
                Tab.GENERAL -> staticEntries
                Tab.SWITCHES -> cachedSwitchEntries
            }
        adapter.submitList(list)
    }

    private fun updateSchemaOptionEntries() {
        val switches = rime.run { schemaCached }.switches
        cachedSwitchEntries = switches.mapNotNull { SwitchOptionEntry.fromSwitch(rime, it) }
        if (activeTab == Tab.SWITCHES) {
            submitActiveList()
        }
    }

    override fun onRimeSchemaUpdated(schema: SchemaItem) {
        updateSchemaOptionEntries()
    }

    override fun onRimeOptionUpdated(value: RimeMessage.OptionMessage.Data) {
        updateSchemaOptionEntries()
    }

    private var viewCreated = false

    override fun onCreateView(): View {
        viewCreated = true
        return view
    }

    override fun refreshColors() {
        if (!viewCreated) return
        (view.adapter as? SwitchOptionAdapter)?.refreshColors()
        updateHeaderStyles()
    }

    override fun onCreateBarView(): View = barExternalView.also { updateHeaderStyles() }

    override fun onAttached() {
        activeTab = Tab.GENERAL
        updateHeaderStyles()
        submitActiveList()
        rime.launchOnReady { api ->
            val data = api.currentSchema().switches
            service.lifecycleScope.launch {
                cachedSwitchEntries = data.mapNotNull { SwitchOptionEntry.fromSwitch(rime, it) }
                if (activeTab == Tab.SWITCHES) {
                    submitActiveList()
                }
            }
        }
    }

    override fun onDetached() {
        popupMenu?.dismiss()
        popupMenu = null
    }

    private fun updateHeaderStyles() {
        if (!::collapseButton.isInitialized) return
        val dark = isDarkTheme()
        val accent = if (dark) DARK_ACCENT_BLUE else LIGHT_ACCENT_BLUE
        val primaryText = if (dark) DARK_TEXT else LIGHT_TEXT
        val inactiveText = if (dark) DARK_INACTIVE else LIGHT_INACTIVE
        val ripple = ColorUtils.setAlphaComponent(primaryText, 30)

        collapseButton.imageTintList = ColorStateList.valueOf(primaryText)
        collapseButton.background = rippleDrawable(ripple)
        settingsButton.imageTintList = ColorStateList.valueOf(primaryText)
        settingsButton.background = rippleDrawable(ripple)

        val isGeneral = activeTab == Tab.GENERAL
        generalTabLabel.setTextColor(if (isGeneral) accent else inactiveText)
        generalTabLabel.typeface = if (isGeneral) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        generalTabIndicator.setBackgroundColor(if (isGeneral) accent else Color.TRANSPARENT)

        switchesTabLabel.setTextColor(if (!isGeneral) accent else inactiveText)
        switchesTabLabel.typeface = if (!isGeneral) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        switchesTabIndicator.setBackgroundColor(if (!isGeneral) accent else Color.TRANSPARENT)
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
        private const val LIGHT_TEXT = 0xFF1C1E21.toInt()
        private const val DARK_TEXT = 0xFFF2F3F5.toInt()
        private const val LIGHT_INACTIVE = 0xFF5A606A.toInt()
        private const val DARK_INACTIVE = 0xFF9EA4B0.toInt()
    }
}
