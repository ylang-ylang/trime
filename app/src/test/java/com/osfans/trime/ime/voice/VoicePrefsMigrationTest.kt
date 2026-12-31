/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.SharedPreferences
import com.osfans.trime.data.prefs.AppPrefs
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class VoicePrefsMigrationTest :
    BehaviorSpec({
        Given("legacy voice server URL migration in AppPrefs") {
            When("checking legacy stt/magi host URLs vs new default and custom URLs") {
                Then("it matches legacy stt and magi variants and leaves voice.cn.csylang.cn and custom endpoints untouched") {
                    AppPrefs.Voice.DEFAULT_SERVER_URL shouldBe "https://voice.cn.csylang.cn"

                    AppPrefs.Voice.isLegacyServerUrl("https://stt.cn.csylang.cn") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("https://stt.cn.csylang.cn/") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("  HTTPS://STT.CN.CSYLANG.CN/// ") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("http://stt.cn.csylang.cn") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("stt.cn.csylang.cn") shouldBe true

                    AppPrefs.Voice.isLegacyServerUrl("https://magi.cn.csylang.cn") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("https://magi.cn.csylang.cn/") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("  HTTPS://MAGI.CN.CSYLANG.CN/// ") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("http://magi.cn.csylang.cn") shouldBe true
                    AppPrefs.Voice.isLegacyServerUrl("magi.cn.csylang.cn") shouldBe true

                    AppPrefs.Voice.isLegacyServerUrl(null) shouldBe false
                    AppPrefs.Voice.isLegacyServerUrl("") shouldBe false
                    AppPrefs.Voice.isLegacyServerUrl("https://voice.cn.csylang.cn") shouldBe false
                    AppPrefs.Voice.isLegacyServerUrl("http://192.168.1.20:8080") shouldBe false
                    AppPrefs.Voice.isLegacyServerUrl("https://stt.cn.csylang.cn:8443") shouldBe false
                    AppPrefs.Voice.isLegacyServerUrl("https://magi.cn.csylang.cn:8443") shouldBe false
                    AppPrefs.Voice.isLegacyServerUrl("https://magi.cn.csylang.cn/custom") shouldBe false
                }
            }

            When("running migrateLegacyVoiceServerUrl against SharedPreferences") {
                Then("it clears legacy stt and magi hosts and preserves new default and custom server URLs") {
                    val legacySttSp = FakeSharedPreferences(mutableMapOf(AppPrefs.Voice.SERVER_URL to "https://stt.cn.csylang.cn"))
                    AppPrefs.migrateLegacyVoiceServerUrl(legacySttSp) shouldBe true
                    legacySttSp.contains(AppPrefs.Voice.SERVER_URL) shouldBe false

                    val legacyMagiSp = FakeSharedPreferences(mutableMapOf(AppPrefs.Voice.SERVER_URL to "https://magi.cn.csylang.cn/"))
                    AppPrefs.migrateLegacyVoiceServerUrl(legacyMagiSp) shouldBe true
                    legacyMagiSp.contains(AppPrefs.Voice.SERVER_URL) shouldBe false

                    val currentSp = FakeSharedPreferences(mutableMapOf(AppPrefs.Voice.SERVER_URL to "https://voice.cn.csylang.cn"))
                    AppPrefs.migrateLegacyVoiceServerUrl(currentSp) shouldBe false
                    currentSp.getString(AppPrefs.Voice.SERVER_URL, null) shouldBe "https://voice.cn.csylang.cn"

                    val customSp = FakeSharedPreferences(mutableMapOf(AppPrefs.Voice.SERVER_URL to "https://custom.example.com"))
                    AppPrefs.migrateLegacyVoiceServerUrl(customSp) shouldBe false
                    customSp.getString(AppPrefs.Voice.SERVER_URL, null) shouldBe "https://custom.example.com"
                }
            }
        }
    })

private class FakeSharedPreferences(
    private val map: MutableMap<String, Any?> = mutableMapOf(),
) : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = map

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? = map[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = map[key] as? MutableSet<String> ?: defValues

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = map[key] as? Int ?: defValue

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = map[key] as? Long ?: defValue

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = map[key] as? Float ?: defValue

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = map[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = map.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(
            key: String?,
            value: String?,
        ): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = values
        }

        override fun putInt(
            key: String?,
            value: Int,
        ): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putLong(
            key: String?,
            value: Long,
        ): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putFloat(
            key: String?,
            value: Float,
        ): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putBoolean(
            key: String?,
            value: Boolean,
        ): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) removals.add(key)
        }

        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clearAll) map.clear()
            removals.forEach { map.remove(it) }
            map.putAll(pending)
        }
    }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}
