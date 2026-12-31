/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

/**
 * Pure Kotlin decision matrix for selecting the lowest-latency, hardware-supported
 * keypress vibration plan across Android API levels and vendor vibrator HALs.
 */
object HapticEffectStrategy {
    const val DEFAULT_TAP_DURATION_MS = 15L
    const val DEFAULT_LONG_PRESS_DURATION_MS = 20L
    const val PRIMITIVE_TAP_SCALE = 0.7f
    const val PRIMITIVE_LONG_PRESS_SCALE = 1.0f
    const val DEFAULT_AMPLITUDE = -1

    private const val API_O = 26
    private const val API_Q = 29
    private const val API_R = 30

    data class HardwareCapabilities(
        val hasVibrator: Boolean,
        val hasAmplitudeControl: Boolean = false,
        val supportsClickPrimitive: Boolean = false,
        val supportsClickEffect: Boolean = false,
        val supportsHeavyClickEffect: Boolean = false,
    )

    sealed interface HapticPlan {
        data class PrimitiveClick(
            val scale: Float,
        ) : HapticPlan

        data class PredefinedEffect(
            val heavy: Boolean,
        ) : HapticPlan

        data class OneShot(
            val durationMs: Long,
            val amplitude: Int,
        ) : HapticPlan

        data class ViewHapticFallback(
            val longPress: Boolean,
            val fallbackDurationMs: Long,
            val fallbackAmplitude: Int,
        ) : HapticPlan
    }

    fun defaultDurationMs(longPress: Boolean): Long = if (longPress) DEFAULT_LONG_PRESS_DURATION_MS else DEFAULT_TAP_DURATION_MS

    fun resolvePlan(
        sdkInt: Int,
        durationMs: Long,
        amplitude: Int,
        longPress: Boolean,
        caps: HardwareCapabilities,
    ): HapticPlan? {
        if (!caps.hasVibrator) return null

        val customAmplitude =
            if (sdkInt >= API_O && caps.hasAmplitudeControl && amplitude in 1..255) {
                amplitude
            } else {
                DEFAULT_AMPLITUDE
            }

        if (durationMs > 0L) {
            return HapticPlan.OneShot(
                durationMs = durationMs,
                amplitude = customAmplitude,
            )
        }

        val fallbackDuration = defaultDurationMs(longPress)

        if (sdkInt < API_Q) {
            return HapticPlan.ViewHapticFallback(
                longPress = longPress,
                fallbackDurationMs = fallbackDuration,
                fallbackAmplitude = customAmplitude,
            )
        }

        if (customAmplitude != DEFAULT_AMPLITUDE) {
            return HapticPlan.OneShot(
                durationMs = fallbackDuration,
                amplitude = customAmplitude,
            )
        }

        return resolveDefaultEffectPlan(
            sdkInt = sdkInt,
            longPress = longPress,
            caps = caps,
        )
    }

    fun resolveDefaultEffectPlan(
        sdkInt: Int,
        longPress: Boolean,
        caps: HardwareCapabilities,
    ): HapticPlan {
        if (sdkInt >= API_R) {
            if (caps.supportsClickPrimitive) {
                return HapticPlan.PrimitiveClick(
                    scale = if (longPress) PRIMITIVE_LONG_PRESS_SCALE else PRIMITIVE_TAP_SCALE,
                )
            }
            val targetEffectSupported =
                if (longPress) caps.supportsHeavyClickEffect else caps.supportsClickEffect
            if (targetEffectSupported) {
                return HapticPlan.PredefinedEffect(heavy = longPress)
            }
            return HapticPlan.OneShot(
                durationMs = defaultDurationMs(longPress),
                amplitude = DEFAULT_AMPLITUDE,
            )
        }
        return HapticPlan.PredefinedEffect(heavy = longPress)
    }
}
