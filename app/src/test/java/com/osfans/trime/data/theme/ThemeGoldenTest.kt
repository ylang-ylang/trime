/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import com.osfans.trime.data.theme.model.KeyActionToken
import com.osfans.trime.data.theme.model.TextKeyboard
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File

/**
 * Golden tests for the shipped themes: parse + decode, key fields compared against the
 * source files value by value.
 *
 * - tongwenfeng.trime.yaml: no librime DSL; decodes as-is, covering anchors/aliases
 *   (style values via `*hgap`/`*jpgd4`/...) and flow mappings (`preset_keys`/`keys`).
 * - trime.yaml: two `__include` entries (librime DSL), expanded by [ThemeDslExpander] before
 *   decoding: `letter` inherits /preset_keyboards/default, `scj6` is a copy of cangjie5.
 */
class ThemeGoldenTest :
    BehaviorSpec({
        Given("the built-in tongwenfeng.trime.yaml") {
            val theme = ThemeTestSupport.decodeBuiltinTheme("tongwenfeng.trime.yaml")

            When("the whole file is decoded") {
                Then("theme header and style scalars are preserved") {
                    theme.name shouldBe "标准"
                    val style = theme.style
                    style.autoCaps shouldBe false
                    style.candidateTextSize shouldBe 18f
                    style.keyTextSize shouldBe 24f
                    style.keyWidth shouldBe 10f
                    style.keyboardHeight shouldBe 250
                    style.keyboardHeightLand shouldBe 200
                }

                Then("style values referenced through anchors/aliases resolve to the anchored values") {
                    // File defines height: {4: &jpgd4 48}, 6: &hgap 4, 7: &sgap 12, 1: &round1 6;
                    // style references them via *jpgd4 / *hgap / *sgap / *round1.
                    val style = theme.style
                    style.keyHeight shouldBe 48
                    style.horizontalGap shouldBe 4
                    style.verticalGap shouldBe 12
                    style.roundCorner shouldBe 6f
                }

                Then("enter labels are decoded") {
                    val enterLabel = theme.style.enterLabels
                    enterLabel.go shouldBe "前往"
                    enterLabel.done shouldBe "完成"
                    enterLabel.default shouldBe "ic@keyboard_return"
                }

                Then("all 51 preset keyboards are decoded") {
                    theme.presetKeyboards.size shouldBe 51
                    theme.presetKeyboards shouldContainKey "default"
                    theme.presetKeyboards shouldContainKey "letter"
                    theme.presetKeyboards shouldContainKey "number"
                    theme.presetKeyboards shouldContainKey "symbols"
                    theme.presetKeyboards shouldContainKey "symbols_en"
                    theme.presetKeyboards shouldContainKey "bqrw1"
                }

                Then("every preset keyboard decodes at least one key") {
                    theme.presetKeyboards.filterValues { it.keys.isEmpty() }.keys shouldBe emptySet()
                }

                Then("the default and letter keyboards decode symmetric 4-row layouts with modern bindings") {
                    val keyboard = theme.presetKeyboards.getValue("default")
                    val letter = theme.presetKeyboards.getValue("letter")
                    keyboard.name shouldBe "26键默认布局"
                    keyboard.author shouldBe "暖暖"
                    keyboard.width shouldBe 10f
                    keyboard.asciiMode shouldBe 0
                    keyboard.resetAsciiMode shouldBe true
                    keyboard.lock shouldBe true
                    keyboard.asciiKeyboard shouldBe "letter"
                    keyboard.labelTransform shouldBe TextKeyboard.LabelTransform.UPPERCASE
                    keyboard.keys.size shouldBe 37

                    val firstKey = keyboard.keys.first()
                    firstKey.click shouldBe KeyActionToken.Plain("q")
                    firstKey.longClick shouldBe KeyActionToken.Plain("1")
                    firstKey.swipeUp shouldBe KeyActionToken.Plain("1")
                    firstKey.keyBackColor shouldBe "bh1"
                    firstKey.keyTextColor shouldBe "th1"

                    // Bottom row sums cleanly to 100% and matches letter keyboard symmetry
                    val bottomRow = keyboard.keys.takeLast(7)
                    bottomRow.map { it.width }.sum() shouldBe 100f
                    bottomRow.map { it.click } shouldBe listOf(
                        KeyActionToken.Plain("Keyboard_symbol_key"),
                        KeyActionToken.Plain("Mode_switch_cn_en"),
                        KeyActionToken.Plain(","),
                        KeyActionToken.Plain("space"),
                        KeyActionToken.Plain("."),
                        KeyActionToken.Plain("Keyboard_number"),
                        KeyActionToken.Plain("Return"),
                    )
                    bottomRow[1].longClick shouldBe KeyActionToken.Plain("IME_switch")
                    bottomRow[3].longClick shouldBe KeyActionToken.Plain("voice_input")
                    bottomRow[3].swipeUp shouldBe null

                    letter.asciiMode shouldBe 1
                    letter.resetAsciiMode shouldBe true
                    letter.labelTransform shouldBe TextKeyboard.LabelTransform.UPPERCASE
                    letter.keys.size shouldBe keyboard.keys.size
                    letter.keys.dropLast(7) shouldBe keyboard.keys.dropLast(7)
                    val letterBottom = letter.keys.takeLast(7)
                    letterBottom.map { it.width }.sum() shouldBe 100f
                    letterBottom[0].click shouldBe KeyActionToken.Plain("Keyboard_symbol_key_en")
                    letterBottom[2].label shouldBe ","
                    letterBottom[4].label shouldBe "."
                }

                Then("number, symbols, symbols_en, and curated liquid_keyboard match Xiaoyi layout geometry") {
                    val number = theme.presetKeyboards.getValue("number")
                    number.keys.size shouldBe 20
                    for (row in 0 until 4) {
                        number.keys.subList(row * 5, (row + 1) * 5).map { it.width } shouldBe
                            listOf(16f, 22f, 22f, 22f, 18f)
                    }

                    val symbols = theme.presetKeyboards.getValue("symbols")
                    val symbolsEn = theme.presetKeyboards.getValue("symbols_en")
                    symbols.keys.size shouldBe symbolsEn.keys.size
                    symbols.keys.takeLast(5).map { it.width }.sum() shouldBe 100f
                    symbolsEn.keys.takeLast(5).map { it.width }.sum() shouldBe 100f

                    theme.liquidKeyboard.getTagList().map { it.label } shouldBe listOf(
                        "常用",
                        "中文",
                        "英文",
                        "网址",
                        "数学",
                        "序号",
                        "特殊",
                        "单位",
                        "拼音",
                        "音标",
                        "希腊",
                        "日文",
                    )
                }

                Then("all 46 color schemes are decoded, with the default scheme intact") {
                    theme.presetColorSchemes.size shouldBe 46
                    val defaultScheme = theme.presetColorSchemes.entries.first { it.key == "default" }
                    defaultScheme.value["name"] shouldBe "标准配色！"
                    defaultScheme.value["dark_scheme"] shouldBe "steam"
                }

                Then("fallback colors override table is decoded") {
                    theme.fallbackColors shouldBe mapOf("candidate_text_color" to "text_color")
                }

                Then("preset keys with inline maps are decoded") {
                    theme.presetKeys shouldContainKey "BRIGHTNESS_DOWN"
                    val brightnessDown = theme.presetKeys.getValue("BRIGHTNESS_DOWN")
                    brightnessDown.label shouldBe "亮度-"
                    brightnessDown.send shouldBe "BRIGHTNESS_DOWN"
                }
            }
        }

        Given("the built-in trime.yaml (with its two __include entries expanded)") {
            val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")

            When("the whole file is decoded") {
                Then("theme header and style scalars are preserved") {
                    theme.name shouldBe "預設"
                    val style = theme.style
                    style.candidateTextSize shouldBe 22f
                    style.keyHeight shouldBe 44
                    style.horizontalGap shouldBe 1
                }

                Then("color schemes and preset keys are decoded") {
                    theme.presetColorSchemes.size shouldBe 37
                    theme.presetKeys.size shouldBe 106
                    val brightnessDown = theme.presetKeys.getValue("BRIGHTNESS_DOWN")
                    brightnessDown.label shouldBe "亮度-"
                    brightnessDown.send shouldBe "BRIGHTNESS_DOWN"
                }

                Then("all 18 plain keyboards are decoded with their keys") {
                    theme.presetKeyboards.size shouldBe 18
                    theme.presetKeyboards shouldContainKey "default"
                    theme.presetKeyboards shouldContainKey "qwerty0"
                    theme.presetKeyboards shouldContainKey "cangjie5"
                    theme.presetKeyboards shouldContainKey "array30"

                    val default = theme.presetKeyboards.getValue("default")
                    default.name shouldBe "預設40鍵"
                    default.width shouldBe 10f
                    default.height shouldBe 44f
                    default.lock shouldBe true
                    default.asciiMode shouldBe 0
                    default.keys.size shouldBe 47
                    default.keys.first().click shouldBe
                        KeyActionToken.Plain("1")
                    default.keys.first().longClick shouldBe
                        KeyActionToken.Plain("!")

                    val qwerty0 = theme.presetKeyboards.getValue("qwerty0")
                    qwerty0.labelTransform shouldBe TextKeyboard.LabelTransform.UPPERCASE
                }

                Then("the __include 'letter' keyboard inherits the default keyboard and overrides its own keys") {
                    val letter = theme.presetKeyboards.getValue("letter")
                    val default = theme.presetKeyboards.getValue("default")
                    letter.asciiMode shouldBe 1
                    letter.resetAsciiMode shouldBe true
                    letter.lock shouldBe false
                    letter.name shouldBe default.name
                    letter.width shouldBe default.width
                    letter.height shouldBe default.height
                    letter.keys.size shouldBe default.keys.size
                    letter.keys.first().click shouldBe default.keys.first().click
                }

                Then("the pure __include 'scj6' keyboard equals cangjie5") {
                    theme.presetKeyboards.getValue("scj6") shouldBe
                        theme.presetKeyboards.getValue("cangjie5")
                }
            }
        }

        Given("tongwenfeng.trime.yaml patched with wanxiang-overlay tongwenfeng.trime.custom.yaml") {
            val baseFile = File("src/main/assets/shared/tongwenfeng.trime.yaml")
            val customFile = File("data/wanxiang-overlay/tongwenfeng.trime.custom.yaml")
            val sources =
                ThemeLoader.SourceLoader { id ->
                    when (id) {
                        "tongwenfeng.trime" -> baseFile
                        "tongwenfeng.trime.custom" -> customFile
                        else -> null
                    }
                }

            When("loaded end-to-end through ThemeLoader.loadFromSource") {
                val result = ThemeLoader.loadFromSource("tongwenfeng.trime", sources = sources)

                Then("source expansion succeeds without falling back to librime") {
                    result.shouldBeInstanceOf<ThemeLoader.ThemeLoadResult.Success>()
                }

                Then("the toolbar is trimmed to 4 clean right-side buttons including voice_input") {
                    val theme = result.shouldBeInstanceOf<ThemeLoader.ThemeLoadResult.Success>().theme
                    theme.toolBar.primaryButton?.action shouldBe "menu_keyboard"
                    theme.toolBar.primaryButton?.foreground?.style shouldBe "ic@dots_horizontal"
                    theme.toolBar.buttons.map { it.action } shouldBe listOf(
                        "Hide",
                        "voice_input",
                        "liquid_keyboard_emoji",
                        "clipboard_window",
                    )
                    val voiceButton = theme.toolBar.buttons.first { it.action == "voice_input" }
                    voiceButton.longPressAction shouldBe "Voice_settings"
                    voiceButton.foreground.style shouldBe "ic@microphone"
                    theme.presetKeys shouldContainKey "voice_input"
                    theme.presetKeys shouldContainKey "Voice_settings"
                    theme.presetKeys shouldContainKey "Mode_switch_cn_en"
                    theme.presetKeys.getValue("Mode_switch_cn_en").states shouldBe listOf("双/英", "英/双")
                    theme.presetKeys shouldContainKey "Keyboard_symbol_key"
                    theme.presetKeys.getValue("Keyboard_symbol_key").label shouldBe "符号"
                }

                Then("slash-path custom patches override style and symmetric light/dark color schemes") {
                    val theme = result.shouldBeInstanceOf<ThemeLoader.ThemeLoadResult.Success>().theme
                    theme.style.keyboardHeight shouldBe 275
                    theme.style.keyboardHeightLand shouldBe 215
                    theme.style.keyHeight shouldBe 54
                    theme.style.horizontalGap shouldBe 5
                    theme.style.verticalGap shouldBe 9
                    theme.style.keyboardPadding shouldBe 4
                    theme.style.keyboardPaddingBottom shouldBe 4
                    theme.style.roundCorner shouldBe 7f
                    theme.style.keyBorder shouldBe 0
                    theme.style.candidateViewHeight shouldBe 36
                    theme.style.candidateTextSize shouldBe 20f
                    theme.style.keyTextSize shouldBe 22f
                    theme.style.keyLongTextSize shouldBe 14f
                    theme.style.symbolTextSize shouldBe 10f
                    theme.style.keySymbolOffsetY shouldBe 2f

                    val light = theme.presetColorSchemes.getValue("default")
                    light["dark_scheme"] shouldBe "dark_modern"
                    light["keyboard_back_color"] shouldBe "0xffeceff3"
                    light["back_color"] shouldBe "0xfff6f7f9"
                    light["key_back_color"] shouldBe "0xffffffff"
                    light["hilited_candidate_back_color"] shouldBe "0x00000000"
                    light["hilited_candidate_text_color"] shouldBe "0xff0a59f7"
                    light["bgn"] shouldBe "0xffd8dde4"
                    light["benter"] shouldBe "0xffd8dde4"

                    theme.presetColorSchemes shouldContainKey "dark_modern"
                    val dark = theme.presetColorSchemes.getValue("dark_modern")
                    dark["name"] shouldBe "暗夜标准"
                    dark["light_scheme"] shouldBe "default"
                    dark["keyboard_back_color"] shouldBe "0xff1a1a1a"
                    dark["back_color"] shouldBe "0xff1a1a1a"
                    dark["key_back_color"] shouldBe "0xff4c4e54"
                    dark["hilited_candidate_back_color"] shouldBe "0x00000000"
                    dark["hilited_candidate_text_color"] shouldBe "0xff4d96ff"
                    dark["bgn"] shouldBe "0xff33353a"
                    dark["benter"] shouldBe "0xff33353a"
                }
            }
        }
    })
