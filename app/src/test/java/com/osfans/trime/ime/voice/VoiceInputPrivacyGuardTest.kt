/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.text.InputType
import android.view.inputmethod.EditorInfo
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class VoiceInputPrivacyGuardTest :
    BehaviorSpec({
        Given("VoiceInputPrivacyGuard editor sensitivity rules") {
            When("EditorInfo is null or incognito personalized learning is disabled") {
                Then("it strictly blocks observation") {
                    VoiceInputPrivacyGuard.isSensitiveEditor(null) shouldBe true
                    VoiceInputPrivacyGuard.isSensitiveInput(
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL,
                        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
                    ) shouldBe true
                }
            }

            When("inputType is any password, PIN, email, or URI variation") {
                Then("every sensitive variation is strictly blocked") {
                    val blockedTypes =
                        listOf(
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                        )
                    for (type in blockedTypes) {
                        VoiceInputPrivacyGuard.isSensitiveInput(inputType = type, imeOptions = 0) shouldBe true
                    }
                }
            }

            When("inputType is normal text, chat, or multiline editor without incognito flag") {
                Then("observation is allowed") {
                    val allowedTypes =
                        listOf(
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
                        )
                    for (type in allowedTypes) {
                        VoiceInputPrivacyGuard.isSensitiveInput(
                            inputType = type,
                            imeOptions = EditorInfo.IME_ACTION_SEND,
                        ) shouldBe false
                    }
                }
            }
        }
    })
