// SPDX-FileCopyrightText: 2015 - 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.ime.keyboard

import com.osfans.trime.data.theme.ThemePrefs
import kotlin.math.roundToInt

/**
 * Pure resolvers for the keyboard geometry cascade (key -> keyboard config ->
 * theme style). The three legacy merge conventions are kept explicit so the
 * semantics stay testable without Android dependencies.
 *
 * Convention A: positive-wins for gaps and heights. A value > 0 overrides the
 * style default; 0 or null means "unset" and falls through to the style value
 * (which may itself be 0). [unit] converts the selected raw value exactly once.
 */
internal fun resolvePositive(
    config: Int?,
    style: Int,
    unit: (Int) -> Int = { it },
): Int = if (config != null && config > 0) unit(config) else unit(style)

/**
 * Convention B: non-negative-wins for corners and borders. The config uses -1
 * as the "absent" sentinel, while 0 is a legal value that overrides the style.
 */
internal fun resolveNonNegative(
    config: Float?,
    style: Float,
): Float = if (config != null && config >= 0f) config else style

/** Int overload of [resolveNonNegative]. */
internal fun resolveNonNegative(
    config: Int?,
    style: Int,
): Int = if (config != null && config >= 0) config else style

/**
 * Convention C: non-zero-wins for the text/hint/press offsets, cascading
 * key -> keyboard -> style. Negative values are legal and kept.
 */
internal fun resolveOffset(
    key: Float,
    keyboard: Float,
    style: Float,
): Float = if (key != 0f) {
    key
} else if (keyboard != 0f) {
    keyboard
} else {
    style
}

/**
 * Picks the landscape value when the keyboard is in landscape mode and the
 * theme provides one; the portrait value is the fallback in every other case.
 */
internal fun pickLandscape(
    value: Int,
    landscapeValue: Int,
    landscape: Boolean,
): Int = if (landscape && landscapeValue > 0) landscapeValue else value

/**
 * Scales a keyboard vertical dimension in pixels by [scalePercent] (clamped to
 * [ThemePrefs.MIN_KEYBOARD_HEIGHT_SCALE]..[ThemePrefs.MAX_KEYBOARD_HEIGHT_SCALE]).
 * Non-positive inputs remain 0; positive inputs stay at least 1 px.
 */
internal fun scaleKeyboardHeight(
    basePx: Int,
    scalePercent: Int,
): Int {
    if (basePx <= 0) return 0
    val clamped =
        scalePercent.coerceIn(
            ThemePrefs.MIN_KEYBOARD_HEIGHT_SCALE,
            ThemePrefs.MAX_KEYBOARD_HEIGHT_SCALE,
        )
    return (basePx * clamped / 100f).roundToInt().coerceAtLeast(1)
}

/**
 * Full-width CJK comma (`，`) and ideographic period (`。`) carry left-aligned
 * ink inside a full-width advance box; detect them so [KeyView] can center
 * their ink visually under top superscripts.
 */
internal fun needsVisualHorizontalCentering(label: String): Boolean = label.length == 1 && (label[0] == '\uFF0C' || label[0] == '\u3002')

/**
 * Returns the horizontal draw offset needed to place a glyph's ink center at
 * the key's center when drawn with [android.graphics.Paint.Align.CENTER].
 */
internal fun visualCenterOffsetX(
    advance: Float,
    boundsLeft: Int,
    boundsRight: Int,
): Float = if (boundsRight > boundsLeft) {
    advance / 2f - (boundsLeft + boundsRight) / 2f
} else {
    0f
}
