/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.text.InputType
import android.view.inputmethod.EditorInfo

/**
 * Strict privacy guard preventing typed-hotword observation in any password, PIN,
 * email, URI, or incognito (`IME_FLAG_NO_PERSONALIZED_LEARNING`) input field.
 */
object VoiceInputPrivacyGuard {
    // Explicit constant values mirror android.text.InputType / android.view.inputmethod.EditorInfo
    // so pure JVM unit tests can exercise every branch cleanly without Robolectric.
    private const val IME_FLAG_NO_PERSONALIZED_LEARNING = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING

    private val SENSITIVE_TEXT_VARIATIONS =
        setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_URI,
        )

    fun isSensitiveEditor(info: EditorInfo?): Boolean {
        if (info == null) return true
        return isSensitiveInput(inputType = info.inputType, imeOptions = info.imeOptions)
    }

    fun isSensitiveInput(
        inputType: Int,
        imeOptions: Int,
    ): Boolean {
        if ((imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) {
            return true
        }
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation in SENSITIVE_TEXT_VARIATIONS
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
