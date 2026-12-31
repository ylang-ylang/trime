/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.bar

import com.osfans.trime.ime.bar.QuickBarStateMachine.BooleanKey.CandidateEmpty
import com.osfans.trime.ime.bar.QuickBarStateMachine.State.Always
import com.osfans.trime.ime.bar.QuickBarStateMachine.State.Candidate
import com.osfans.trime.ime.bar.QuickBarStateMachine.State.Tab
import com.osfans.trime.ime.bar.QuickBarStateMachine.State.Voice
import com.osfans.trime.ime.bar.QuickBarStateMachine.TransitionEvent.BarBoardWindowAttached
import com.osfans.trime.ime.bar.QuickBarStateMachine.TransitionEvent.CandidatesUpdated
import com.osfans.trime.ime.bar.QuickBarStateMachine.TransitionEvent.VoiceStarted
import com.osfans.trime.ime.bar.QuickBarStateMachine.TransitionEvent.VoiceStopped
import com.osfans.trime.ime.bar.QuickBarStateMachine.TransitionEvent.WindowDetached
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class QuickBarStateMachineTest :
    BehaviorSpec({
        Given("QuickBarStateMachine with inline Voice state") {
            When("VoiceStarted is pushed from Always, Candidate, or Tab") {
                Then("every source state transitions cleanly to Voice (ordinal 3)") {
                    Voice.ordinal shouldBe 3

                    val fromAlways = QuickBarStateMachine.new {}
                    fromAlways.currentState shouldBe Always
                    fromAlways.push(VoiceStarted)
                    fromAlways.currentState shouldBe Voice

                    val fromCandidate = QuickBarStateMachine.new {}
                    fromCandidate.push(CandidatesUpdated, CandidateEmpty to false)
                    fromCandidate.currentState shouldBe Candidate
                    fromCandidate.push(VoiceStarted)
                    fromCandidate.currentState shouldBe Voice

                    val fromTab = QuickBarStateMachine.new {}
                    fromTab.push(BarBoardWindowAttached)
                    fromTab.currentState shouldBe Tab
                    fromTab.push(VoiceStarted)
                    fromTab.currentState shouldBe Voice
                }
            }

            When("CandidatesUpdated fires while in Voice state") {
                Then("it stays in Voice and records CandidateEmpty for when Voice stops") {
                    val observed = mutableListOf<QuickBarStateMachine.State>()
                    val sm = QuickBarStateMachine.new { observed += it }

                    sm.push(VoiceStarted)
                    sm.currentState shouldBe Voice
                    observed shouldBe listOf(Voice)

                    sm.push(CandidatesUpdated, CandidateEmpty to false)
                    sm.currentState shouldBe Voice
                    sm.getBooleanState(CandidateEmpty) shouldBe false
                    observed shouldBe listOf(Voice)

                    sm.push(VoiceStopped)
                    sm.currentState shouldBe Candidate
                    observed shouldBe listOf(Voice, Candidate)
                }
            }

            When("VoiceStopped fires with empty vs non-empty candidates") {
                Then("it returns to Always when CandidateEmpty is true and Candidate when false") {
                    val smEmpty = QuickBarStateMachine.new {}
                    smEmpty.push(VoiceStarted)
                    smEmpty.push(CandidatesUpdated, CandidateEmpty to true)
                    smEmpty.push(VoiceStopped)
                    smEmpty.currentState shouldBe Always

                    val smNonEmpty = QuickBarStateMachine.new {}
                    smNonEmpty.push(CandidatesUpdated, CandidateEmpty to false)
                    smNonEmpty.push(VoiceStarted)
                    smNonEmpty.push(VoiceStopped)
                    smNonEmpty.currentState shouldBe Candidate
                }
            }

            When("a BarBoardWindow attaches while in Voice state under either receiver broadcast order") {
                Then("BarBoardWindowAttached first then VoiceStopped keeps Tab with zero extra state callback") {
                    val observed = mutableListOf<QuickBarStateMachine.State>()
                    val sm = QuickBarStateMachine.new { observed += it }
                    sm.push(VoiceStarted)
                    sm.push(BarBoardWindowAttached)
                    sm.currentState shouldBe Tab
                    observed shouldBe listOf(Voice, Tab)

                    sm.push(VoiceStopped)
                    sm.currentState shouldBe Tab
                    observed shouldBe listOf(Voice, Tab)
                }

                Then("VoiceStopped first then BarBoardWindowAttached also converges cleanly to Tab") {
                    val observed = mutableListOf<QuickBarStateMachine.State>()
                    val sm = QuickBarStateMachine.new { observed += it }
                    sm.push(VoiceStarted)
                    sm.push(VoiceStopped)
                    sm.push(BarBoardWindowAttached)
                    sm.currentState shouldBe Tab
                    observed shouldBe listOf(Voice, Always, Tab)
                }
            }

            When("triggering voice from a BarBoardWindow such as SwitchOptionWindow") {
                Then("detaching the bar window to KeyboardWindow before VoiceStarted lands cleanly in Voice") {
                    val observed = mutableListOf<QuickBarStateMachine.State>()
                    val sm = QuickBarStateMachine.new { observed += it }
                    sm.push(BarBoardWindowAttached)
                    sm.currentState shouldBe Tab

                    sm.push(WindowDetached)
                    sm.currentState shouldBe Always

                    sm.push(VoiceStarted)
                    sm.currentState shouldBe Voice
                    observed shouldBe listOf(Tab, Always, Voice)
                }
            }
        }
    })
