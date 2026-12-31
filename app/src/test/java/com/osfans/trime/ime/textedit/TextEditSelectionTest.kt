/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.textedit

import android.view.KeyEvent
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class TextEditSelectionTest :
    BehaviorSpec({
        Given("TextEditController cursor navigation and selection toggle") {
            When("navigating without selection active") {
                val controller = TextEditController()

                Then("arrow and Home/End dispatches use metaState 0") {
                    controller.selecting shouldBe false
                    controller.dispatchNavigation(TextEditController.Direction.LEFT) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_DPAD_LEFT, 0)
                    controller.dispatchNavigation(TextEditController.Direction.RIGHT) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_DPAD_RIGHT, 0)
                    controller.dispatchNavigation(TextEditController.Direction.UP) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_DPAD_UP, 0)
                    controller.dispatchNavigation(TextEditController.Direction.DOWN) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_DPAD_DOWN, 0)
                    controller.dispatchNavigation(TextEditController.Direction.HOME) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_MOVE_HOME, 0)
                    controller.dispatchNavigation(TextEditController.Direction.END) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_MOVE_END, 0)
                }
            }

            When("selection mode is toggled ON") {
                val controller = TextEditController()
                controller.toggleSelecting() shouldBe true

                Then("navigation keys carry META_SHIFT_ON to expand selection") {
                    controller.dispatchNavigation(TextEditController.Direction.LEFT) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_SHIFT_ON)
                    controller.dispatchNavigation(TextEditController.Direction.END) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_SHIFT_ON)
                    controller.selecting shouldBe true
                }

                Then("non-navigation editing actions clear selection mode") {
                    controller.dispatchAction(TextEditController.Action.COPY) shouldBe
                        TextEditController.KeyDispatch(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
                    controller.selecting shouldBe false
                    controller.dispatchNavigation(TextEditController.Direction.RIGHT).metaState shouldBe 0
                }
            }
        }

        Given("Circular D-Pad hit classification") {
            When("touching inside center, inside each quadrant, and outside outer radius") {
                Then("each hit resolves to the exact expected target") {
                    TextEditController.classifyDpadHit(0f, 0f, 30f, 80f) shouldBe TextEditController.HitTarget.CenterSelect
                    TextEditController.classifyDpadHit(10f, -10f, 30f, 80f) shouldBe TextEditController.HitTarget.CenterSelect
                    TextEditController.classifyDpadHit(0f, -60f, 30f, 80f) shouldBe
                        TextEditController.HitTarget.Quadrant(TextEditController.Direction.UP)
                    TextEditController.classifyDpadHit(0f, 60f, 30f, 80f) shouldBe
                        TextEditController.HitTarget.Quadrant(TextEditController.Direction.DOWN)
                    TextEditController.classifyDpadHit(-60f, 5f, 30f, 80f) shouldBe
                        TextEditController.HitTarget.Quadrant(TextEditController.Direction.LEFT)
                    TextEditController.classifyDpadHit(60f, -5f, 30f, 80f) shouldBe
                        TextEditController.HitTarget.Quadrant(TextEditController.Direction.RIGHT)
                    TextEditController.classifyDpadHit(90f, 0f, 30f, 80f) shouldBe TextEditController.HitTarget.Outside
                }
            }
        }
    })
