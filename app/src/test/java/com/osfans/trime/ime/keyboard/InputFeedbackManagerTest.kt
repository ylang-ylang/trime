/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import com.osfans.trime.ime.keyboard.HapticEffectStrategy.HapticPlan
import com.osfans.trime.ime.keyboard.HapticEffectStrategy.HardwareCapabilities
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class InputFeedbackManagerTest :
    BehaviorSpec({
        Given("capability-gated haptic effect strategy on API 30+ (Android 11-15)") {
            When("device has no vibrator") {
                Then("it returns null regardless of duration or amplitude") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = false,
                        caps = HardwareCapabilities(hasVibrator = false),
                    ) shouldBe null
                }
            }

            When("PRIMITIVE_CLICK is supported (e.g. Pixel 9 / modern flagship LRA)") {
                val caps =
                    HardwareCapabilities(
                        hasVibrator = true,
                        hasAmplitudeControl = true,
                        supportsClickPrimitive = true,
                        supportsClickEffect = true,
                        supportsHeavyClickEffect = true,
                    )

                Then("default tap uses PRIMITIVE_CLICK at 0.7f and long-press uses 1.0f") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = false,
                        caps = caps,
                    ) shouldBe HapticPlan.PrimitiveClick(scale = 0.7f)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = true,
                        caps = caps,
                    ) shouldBe HapticPlan.PrimitiveClick(scale = 1.0f)
                }
            }

            When("PRIMITIVE_CLICK is unsupported but predefined EFFECT_CLICK / EFFECT_HEAVY_CLICK is supported") {
                val clickOnlyCaps =
                    HardwareCapabilities(
                        hasVibrator = true,
                        hasAmplitudeControl = true,
                        supportsClickPrimitive = false,
                        supportsClickEffect = true,
                        supportsHeavyClickEffect = false,
                    )

                Then("tap falls back to PredefinedEffect(heavy=false) and unsupported long-press falls back to 20ms OneShot") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 34,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = false,
                        caps = clickOnlyCaps,
                    ) shouldBe HapticPlan.PredefinedEffect(heavy = false)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 34,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = true,
                        caps = clickOnlyCaps,
                    ) shouldBe HapticPlan.OneShot(durationMs = 20L, amplitude = HapticEffectStrategy.DEFAULT_AMPLITUDE)
                }

                Then("when both predefined effects are supported, long-press uses PredefinedEffect(heavy=true)") {
                    val bothEffectsCaps = clickOnlyCaps.copy(supportsHeavyClickEffect = true)
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 34,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = true,
                        caps = bothEffectsCaps,
                    ) shouldBe HapticPlan.PredefinedEffect(heavy = true)
                }
            }

            When("neither PRIMITIVE_CLICK nor predefined effects are supported (e.g. Honor MagicOS / vendor HAL returning NO/UNKNOWN)") {
                val oneShotOnlyCaps =
                    HardwareCapabilities(
                        hasVibrator = true,
                        hasAmplitudeControl = false,
                        supportsClickPrimitive = false,
                        supportsClickEffect = false,
                        supportsHeavyClickEffect = false,
                    )

                Then("it falls back cleanly to 15ms tap / 20ms long-press OneShot with DEFAULT_AMPLITUDE") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 33,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = false,
                        caps = oneShotOnlyCaps,
                    ) shouldBe HapticPlan.OneShot(durationMs = 15L, amplitude = HapticEffectStrategy.DEFAULT_AMPLITUDE)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 33,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = true,
                        caps = oneShotOnlyCaps,
                    ) shouldBe HapticPlan.OneShot(durationMs = 20L, amplitude = HapticEffectStrategy.DEFAULT_AMPLITUDE)
                }
            }
        }

        Given("API 29 (Android 10) and legacy API <29 behavior") {
            val caps = HardwareCapabilities(hasVibrator = true, hasAmplitudeControl = true)

            When("running on API 29 with default duration and amplitude") {
                Then("it selects PredefinedEffect for tap and long-press") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 29,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = false,
                        caps = caps,
                    ) shouldBe HapticPlan.PredefinedEffect(heavy = false)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 29,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = true,
                        caps = caps,
                    ) shouldBe HapticPlan.PredefinedEffect(heavy = true)
                }
            }

            When("running on API 28 with default duration") {
                Then("it returns ViewHapticFallback with 15ms/20ms fallback duration") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 28,
                        durationMs = 0L,
                        amplitude = 0,
                        longPress = false,
                        caps = caps,
                    ) shouldBe HapticPlan.ViewHapticFallback(
                        longPress = false,
                        fallbackDurationMs = 15L,
                        fallbackAmplitude = HapticEffectStrategy.DEFAULT_AMPLITUDE,
                    )
                }
            }
        }

        Given("explicit custom duration and amplitude preferences") {
            val capsWithAmp = HardwareCapabilities(hasVibrator = true, hasAmplitudeControl = true, supportsClickPrimitive = true)
            val capsNoAmp = HardwareCapabilities(hasVibrator = true, hasAmplitudeControl = false, supportsClickPrimitive = true)

            When("user sets custom duration > 0") {
                Then("it honors explicit duration and amplitude (or DEFAULT_AMPLITUDE when hardware lacks amplitude control)") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 25L,
                        amplitude = 180,
                        longPress = false,
                        caps = capsWithAmp,
                    ) shouldBe HapticPlan.OneShot(durationMs = 25L, amplitude = 180)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 25L,
                        amplitude = 180,
                        longPress = false,
                        caps = capsNoAmp,
                    ) shouldBe HapticPlan.OneShot(durationMs = 25L, amplitude = HapticEffectStrategy.DEFAULT_AMPLITUDE)
                }
            }

            When("user sets default duration (0) with custom amplitude (1..255)") {
                Then("it uses 15ms tap / 20ms long-press OneShot with explicit amplitude when supported, else falls back to primitive") {
                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 0L,
                        amplitude = 128,
                        longPress = false,
                        caps = capsWithAmp,
                    ) shouldBe HapticPlan.OneShot(durationMs = 15L, amplitude = 128)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 0L,
                        amplitude = 128,
                        longPress = true,
                        caps = capsWithAmp,
                    ) shouldBe HapticPlan.OneShot(durationMs = 20L, amplitude = 128)

                    HapticEffectStrategy.resolvePlan(
                        sdkInt = 35,
                        durationMs = 0L,
                        amplitude = 128,
                        longPress = false,
                        caps = capsNoAmp,
                    ) shouldBe HapticPlan.PrimitiveClick(scale = 0.7f)
                }
            }
        }
    })
