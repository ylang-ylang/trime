/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import com.osfans.trime.ime.voice.VoiceInlineDecision.KeyInterceptDecision
import com.osfans.trime.ime.voice.VoiceInlineDecision.TriggerDecision
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class VoiceInlineDecisionTest :
    BehaviorSpec({
        Given("inline voice trigger toggle decisions") {
            When("evaluating repeated voice trigger across every state") {
                Then("IDLE and NOTICE start, CONNECTING and LISTENING stop/finalize, FINALIZING ignores") {
                    VoiceInlineDecision.decideTrigger(VoiceInlineState.IDLE) shouldBe TriggerDecision.START_SESSION
                    VoiceInlineDecision.decideTrigger(VoiceInlineState.NOTICE) shouldBe TriggerDecision.START_SESSION
                    VoiceInlineDecision.decideTrigger(VoiceInlineState.CONNECTING) shouldBe TriggerDecision.STOP_AND_FINALIZE
                    VoiceInlineDecision.decideTrigger(VoiceInlineState.LISTENING) shouldBe TriggerDecision.STOP_AND_FINALIZE
                    VoiceInlineDecision.decideTrigger(VoiceInlineState.FINALIZING) shouldBe TriggerDecision.IGNORE
                }
            }
        }

        Given("spacebar long-press release in HOLD vs TAP mode") {
            When("started from spacebar long-press in HOLD mode") {
                Then("releasing finger stops and finalizes while LISTENING or CONNECTING") {
                    VoiceInlineDecision.decideSpaceLongPressRelease(
                        state = VoiceInlineState.LISTENING,
                        startedFromSpaceLongPress = true,
                        isHoldMode = true,
                    ) shouldBe true
                    VoiceInlineDecision.decideSpaceLongPressRelease(
                        state = VoiceInlineState.CONNECTING,
                        startedFromSpaceLongPress = true,
                        isHoldMode = true,
                    ) shouldBe true
                    VoiceInlineDecision.decideSpaceLongPressRelease(
                        state = VoiceInlineState.FINALIZING,
                        startedFromSpaceLongPress = true,
                        isHoldMode = true,
                    ) shouldBe false
                    VoiceInlineDecision.decideSpaceLongPressRelease(
                        state = VoiceInlineState.NOTICE,
                        startedFromSpaceLongPress = true,
                        isHoldMode = true,
                    ) shouldBe false
                }
            }

            When("in TAP mode or not started from spacebar long-press") {
                Then("releasing finger never stops the session") {
                    VoiceInlineDecision.decideSpaceLongPressRelease(
                        state = VoiceInlineState.LISTENING,
                        startedFromSpaceLongPress = true,
                        isHoldMode = false,
                    ) shouldBe false
                    VoiceInlineDecision.decideSpaceLongPressRelease(
                        state = VoiceInlineState.LISTENING,
                        startedFromSpaceLongPress = false,
                        isHoldMode = true,
                    ) shouldBe false
                }
            }
        }

        Given("seamless keyboard key interception while voice is active") {
            When("voice is IDLE or the key itself is a voice trigger") {
                Then("it passes through untouched") {
                    VoiceInlineDecision.decideKeyInterception(
                        state = VoiceInlineState.IDLE,
                        isVoiceTrigger = false,
                        isBackspace = false,
                        latestText = "ignored",
                    ) shouldBe KeyInterceptDecision.PASSTHROUGH

                    VoiceInlineDecision.decideKeyInterception(
                        state = VoiceInlineState.LISTENING,
                        isVoiceTrigger = true,
                        isBackspace = false,
                        latestText = "你好",
                    ) shouldBe KeyInterceptDecision.PASSTHROUGH
                }
            }

            When("voice is in NOTICE state and any non-voice key is pressed") {
                Then("it dismisses the notice and lets the key execute immediately") {
                    VoiceInlineDecision.decideKeyInterception(
                        state = VoiceInlineState.NOTICE,
                        isVoiceTrigger = false,
                        isBackspace = false,
                        latestText = "",
                    ) shouldBe KeyInterceptDecision.DISMISS_NOTICE_AND_PASSTHROUGH

                    VoiceInlineDecision.decideKeyInterception(
                        state = VoiceInlineState.NOTICE,
                        isVoiceTrigger = false,
                        isBackspace = true,
                        latestText = "",
                    ) shouldBe KeyInterceptDecision.DISMISS_NOTICE_AND_PASSTHROUGH
                }
            }

            When("Backspace is pressed during CONNECTING, LISTENING, or FINALIZING") {
                Then("it consumes Backspace when interim text exists and passes through when blank") {
                    for (state in listOf(VoiceInlineState.CONNECTING, VoiceInlineState.LISTENING, VoiceInlineState.FINALIZING)) {
                        VoiceInlineDecision.decideKeyInterception(
                            state = state,
                            isVoiceTrigger = false,
                            isBackspace = true,
                            latestText = "今天天气",
                        ) shouldBe KeyInterceptDecision.CANCEL_AND_CONSUME

                        VoiceInlineDecision.decideKeyInterception(
                            state = state,
                            isVoiceTrigger = false,
                            isBackspace = true,
                            latestText = "   ",
                        ) shouldBe KeyInterceptDecision.CANCEL_AND_PASSTHROUGH
                    }
                }
            }

            When("a regular key is pressed during CONNECTING, LISTENING, or FINALIZING") {
                Then("it commits non-blank interim text + passes through, or cancels + passes through when blank") {
                    for (state in listOf(VoiceInlineState.CONNECTING, VoiceInlineState.LISTENING, VoiceInlineState.FINALIZING)) {
                        VoiceInlineDecision.decideKeyInterception(
                            state = state,
                            isVoiceTrigger = false,
                            isBackspace = false,
                            latestText = "你好世界",
                        ) shouldBe KeyInterceptDecision.COMMIT_AND_PASSTHROUGH

                        VoiceInlineDecision.decideKeyInterception(
                            state = state,
                            isVoiceTrigger = false,
                            isBackspace = false,
                            latestText = "",
                        ) shouldBe KeyInterceptDecision.CANCEL_AND_PASSTHROUGH
                    }
                }
            }
        }

        Given("duration formatting and notice timeouts") {
            When("formatting elapsed seconds") {
                Then("it formats as MM:SS and clamps negative values to 00:00") {
                    VoiceInlineDecision.formatDuration(-5) shouldBe "00:00"
                    VoiceInlineDecision.formatDuration(0) shouldBe "00:00"
                    VoiceInlineDecision.formatDuration(4) shouldBe "00:04"
                    VoiceInlineDecision.formatDuration(65) shouldBe "01:05"
                    VoiceInlineDecision.EMPTY_NOTICE_DISMISS_MS shouldBe 2_500L
                    VoiceInlineDecision.ERROR_NOTICE_DISMISS_MS shouldBe 4_500L
                }
            }
        }
    })
