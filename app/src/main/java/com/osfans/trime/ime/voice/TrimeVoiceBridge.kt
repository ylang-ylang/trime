/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import com.osfans.trime.TrimeApplication
import com.osfans.trime.data.prefs.AppPrefs
import io.voicebridge.android.VoiceBridgeClient
import io.voicebridge.core.BridgeLogger
import io.voicebridge.core.VoiceBridgeConfig
import io.voicebridge.core.VoiceBridgeTextUtils
import io.voicebridge.core.VoiceBridgeTransport
import timber.log.Timber

/**
 * Shared thin facade wiring Trime's [AppPrefs.Voice] settings and [Timber] logger
 * into the standalone zero-hardcode [VoiceBridgeClient].
 */
object TrimeVoiceBridge {
    private val timberLogger =
        object : BridgeLogger {
            override fun debug(message: String) = Timber.d(message)

            override fun info(message: String) = Timber.i(message)

            override fun warn(
                message: String,
                throwable: Throwable?,
            ) {
                if (throwable != null) {
                    Timber.w(throwable, message)
                } else {
                    Timber.w(message)
                }
            }

            override fun error(
                message: String,
                throwable: Throwable?,
            ) {
                if (throwable != null) {
                    Timber.e(throwable, message)
                } else {
                    Timber.e(message)
                }
            }
        }

    val client: VoiceBridgeClient by lazy {
        VoiceBridgeClient(
            configProvider = {
                val prefs = AppPrefs.defaultInstance().voice
                VoiceBridgeConfig(
                    serverUrl =
                    prefs.serverUrl
                        .getValue()
                        .trim()
                        .ifEmpty { AppPrefs.Voice.DEFAULT_SERVER_URL },
                    apiToken = prefs.apiToken.getValue(),
                    clientTag = "trime",
                    hotwordsProvider = {
                        VoiceBridgeTextUtils.parseHotwords(prefs.hotwords.getValue())
                    },
                )
            },
            transport = VoiceBridgeTransport(logger = timberLogger),
            logger = timberLogger,
        )
    }

    fun recordTypedText(
        text: String,
        corrected: Boolean = false,
    ) {
        if (text.isBlank()) return
        if (TrimeApplication.getInstance().isDirectBootMode) return
        if (AppPrefs.defaultInstance().voice.apiToken.getValue().isBlank()) return
        client.recordTypedText(text, corrected = corrected)
    }

    fun flushPendingHotwords() {
        if (TrimeApplication.getInstance().isDirectBootMode) return
        if (AppPrefs.defaultInstance().voice.apiToken.getValue().isBlank()) return
        client.flushPendingHotwords()
    }
}
