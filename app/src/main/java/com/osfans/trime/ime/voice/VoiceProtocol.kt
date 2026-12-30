/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

/**
 * Pure Kotlin protocol codec and helpers for `raft-stt-sidecar`.
 *
 * Intentionally free of Android framework dependencies so every encoding,
 * parsing, URL normalization, masking, and UTF-16 slicing rule is covered
 * by fast JVM unit tests.
 */
object VoiceProtocol {
    const val DEFAULT_SERVER_URL = "https://magi.cn.csylang.cn"
    const val SAMPLE_RATE_HZ = 16_000
    const val BYTES_PER_SAMPLE = 2
    const val CHUNK_DURATION_MS = 100
    const val CHUNK_BYTES = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE * CHUNK_DURATION_MS / 1000 // 3200
    const val MAX_AUDIO_BUFFER_BYTES = 6 * 1024 * 1024 // 6 MiB
    const val MAX_HOTWORDS = 50
    const val WS_CLOSE_NORMAL = 1000
    const val WS_CLOSE_PERMIT_EXPIRED = 4001
    const val WS_CLOSE_INVALID_PERMIT = 4003
    const val PERMIT_REFRESH_MARGIN_MS = 60_000L
    const val FINAL_RESULT_TIMEOUT_MS = 20_000L
    const val DEFAULT_LANGUAGE = "zh"
    const val ERROR_CODE_PERMIT_EXPIRED = "permit_expired"
    const val ERROR_CODE_INVALID_PERMIT = "invalid_permit"

    private val HOTWORD_SEPARATORS = Regex("[,，、;；\\r\\n]+")
    private val LEGACY_SERVER_URLS =
        setOf(
            "https://stt.cn.csylang.cn",
            "http://stt.cn.csylang.cn",
            "stt.cn.csylang.cn",
        )

    @OptIn(ExperimentalSerializationApi::class)
    val json: Json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

    @Serializable
    data class HealthResponse(
        val ok: Boolean = false,
        val status: String = "",
        val codecs: List<String> = emptyList(),
    ) {
        val isHealthy: Boolean
            get() = ok || status.equals("ok", ignoreCase = true)
    }

    @Serializable
    data class PermitRequest(
        val sub: String = "trime",
        val purpose: String = "dictation",
        @SerialName("protocol_version")
        val protocolVersion: Int,
        val mode: String,
        val reusable: Boolean? = null,
        val refine: String,
        val language: String = DEFAULT_LANGUAGE,
    )

    @Serializable
    data class PermitResponse(
        val permit: String = "",
        val jti: String = "",
        val url: String = "",
        @SerialName("ttl_ms")
        val ttlMs: Long = 0L,
        @SerialName("max_duration_ms")
        val maxDurationMs: Long = 0L,
        val reusable: Boolean = false,
    )

    @Serializable
    data class StartFrame(
        val deck: String = "start",
        val v: Int = 2,
        @SerialName("sample_rate")
        val sampleRate: Int = SAMPLE_RATE_HZ,
        val codec: String = "pcm16",
        val mode: String = "tap",
        val language: String = DEFAULT_LANGUAGE,
        val hotwords: List<String>? = null,
    )

    @Serializable
    data class DictateResponse(
        val text: String = "",
        @SerialName("raw_text")
        val rawText: String = "",
        @SerialName("duration_ms")
        val durationMs: Long = 0L,
        val refined: Boolean = false,
        @SerialName("session_id")
        val sessionId: String = "",
    )

    sealed interface ServerEvent {
        data class Ready(
            val sessionId: String,
            val traceId: String,
        ) : ServerEvent

        data class Text(
            val text: String,
            val stableLen: Int,
            val refined: Boolean,
        ) : ServerEvent

        data object Done : ServerEvent

        data class Error(
            val code: String,
            val message: String,
        ) : ServerEvent

        data class Unknown(
            val deck: String,
        ) : ServerEvent
    }

    data class SplitVoiceText(
        val stable: String,
        val partial: String,
    )

    fun refineValue(enableRefine: Boolean): String = if (enableRefine) "session" else "none"

    fun normalizeMode(rawMode: String): String = when (rawMode.trim().lowercase()) {
        "hold" -> "hold"
        else -> "tap"
    }

    fun isLegacyServerUrl(rawUrl: String?): Boolean {
        val normalized = rawUrl?.trim()?.trimEnd('/')?.lowercase() ?: return false
        return normalized in LEGACY_SERVER_URLS
    }

    fun normalizeBaseUrl(rawUrl: String): String {
        val candidate = rawUrl.trim().ifEmpty { DEFAULT_SERVER_URL }.trimEnd('/')
        require(candidate.startsWith("https://") || candidate.startsWith("http://")) {
            "Server URL must start with https:// or http://"
        }
        return candidate
    }

    fun toWebSocketUrl(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        val wsBase =
            when {
                normalized.startsWith("https://") -> "wss://${normalized.removePrefix("https://")}"
                normalized.startsWith("http://") -> "ws://${normalized.removePrefix("http://")}"
                else -> throw IllegalArgumentException("Unsupported scheme in URL")
            }
        return "$wsBase/v1/stream"
    }

    fun healthUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/health"

    fun permitsUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/v1/permits"

    fun dictateUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/v1/dictate"

    fun wsSubprotocol(permit: String): String = "bearer.$permit"

    fun isPermitRejectedErrorCode(code: String): Boolean = code == ERROR_CODE_PERMIT_EXPIRED || code == ERROR_CODE_INVALID_PERMIT

    fun isPermitRejectedCloseCode(code: Int): Boolean = code == WS_CLOSE_PERMIT_EXPIRED || code == WS_CLOSE_INVALID_PERMIT

    fun buildPermitRequest(
        mode: String,
        enableRefine: Boolean,
        language: String = DEFAULT_LANGUAGE,
    ): String {
        val normalizedMode = mode.trim().lowercase()
        val request =
            when (normalizedMode) {
                "ws" ->
                    PermitRequest(
                        protocolVersion = 3,
                        mode = "ws",
                        reusable = true,
                        refine = refineValue(enableRefine),
                        language = language,
                    )

                "http" ->
                    PermitRequest(
                        protocolVersion = 2,
                        mode = "http",
                        reusable = null,
                        refine = refineValue(enableRefine),
                        language = language,
                    )

                else -> throw IllegalArgumentException("Unsupported permit mode: $mode")
            }
        return json.encodeToString(PermitRequest.serializer(), request)
    }

    fun parseHealthResponse(raw: String): HealthResponse = json.decodeFromString(HealthResponse.serializer(), raw)

    fun parsePermitResponse(raw: String): PermitResponse {
        val parsed = json.decodeFromString(PermitResponse.serializer(), raw)
        require(parsed.permit.isNotBlank()) { "Permit response missing permit" }
        return parsed
    }

    fun parseDictateResponse(raw: String): DictateResponse = json.decodeFromString(DictateResponse.serializer(), raw)

    fun parseHotwords(
        raw: String,
        maxCount: Int = MAX_HOTWORDS,
    ): List<String> {
        if (raw.isBlank() || maxCount <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        for (part in raw.split(HOTWORD_SEPARATORS)) {
            val word = part.trim()
            if (word.isNotEmpty()) {
                seen.add(word)
                if (seen.size >= maxCount) break
            }
        }
        return seen.toList()
    }

    fun buildStartFrame(
        mode: String,
        hotwords: List<String> = emptyList(),
        language: String = DEFAULT_LANGUAGE,
    ): String {
        val cleanHotwords =
            hotwords
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_HOTWORDS)
                .toList()
        val frame =
            StartFrame(
                mode = normalizeMode(mode),
                language = language,
                hotwords = cleanHotwords.takeIf { it.isNotEmpty() },
            )
        return json.encodeToString(StartFrame.serializer(), frame)
    }

    fun buildStopFrame(): String = """{"deck":"stop"}"""

    fun parseServerEvent(raw: String): ServerEvent {
        val obj: JsonObject = json.parseToJsonElement(raw).jsonObject
        val deck = obj["deck"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return when (deck) {
            "ready" ->
                ServerEvent.Ready(
                    sessionId = obj["session_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    traceId = obj["trace_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

            "text" ->
                ServerEvent.Text(
                    text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    stableLen = obj["stable_len"]?.jsonPrimitive?.intOrNull ?: 0,
                    refined = obj["refined"]?.jsonPrimitive?.booleanOrNull ?: false,
                )

            "done" -> ServerEvent.Done

            "error" ->
                ServerEvent.Error(
                    code = obj["code"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    message = obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

            else -> ServerEvent.Unknown(deck)
        }
    }

    /**
     * Splits cumulative [text] by UTF-16 code unit length [stableLen], matching
     * Kotlin [String.length] with bounds clamping.
     */
    fun splitTextByStableLen(
        text: String,
        stableLen: Int,
    ): SplitVoiceText {
        val clamped = stableLen.coerceIn(0, text.length)
        return SplitVoiceText(
            stable = text.substring(0, clamped),
            partial = text.substring(clamped),
        )
    }

    /**
     * Masks an API token for UI summaries without ever revealing the full secret.
     * Returns null when the input is blank.
     */
    fun maskSecretToken(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length <= 4) return "••••"
        return "••••${trimmed.takeLast(4)}"
    }

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4])
            sb.append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }

    /**
     * Best-effort extraction of an error message from a server JSON body.
     */
    fun parseHttpErrorMessage(rawBody: String?): String? {
        if (rawBody.isNullOrBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(rawBody).jsonObject
            obj["message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["error"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: obj["code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
