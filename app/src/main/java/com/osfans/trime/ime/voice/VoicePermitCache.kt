/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

/**
 * Thread-safe in-memory cache for reusable WebSocket permits issued by `raft-stt-sidecar`.
 *
 * Keyed by `(baseUrl, tokenSha256, refine)` so changing server URL, token, or refine
 * mode never reuses an incompatible permit. Proactively expires entries within
 * [refreshMarginMs] (default 60s) of server TTL.
 */
class VoicePermitCache(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val refreshMarginMs: Long = VoiceProtocol.PERMIT_REFRESH_MARGIN_MS,
) {
    data class Key(
        val baseUrl: String,
        val tokenSha256: String,
        val refine: String,
    ) {
        companion object {
            fun from(
                baseUrl: String,
                apiToken: String,
                enableRefine: Boolean,
            ): Key = Key(
                baseUrl = VoiceProtocol.normalizeBaseUrl(baseUrl),
                tokenSha256 = VoiceProtocol.sha256Hex(apiToken.trim()),
                refine = VoiceProtocol.refineValue(enableRefine),
            )
        }
    }

    data class Entry(
        val permit: String,
        val expiresAtMs: Long,
        val maxDurationMs: Long,
    )

    private val lock = Any()
    private val entries = mutableMapOf<Key, Entry>()

    fun getValid(key: Key): Entry? = synchronized(lock) {
        val entry = entries[key] ?: return null
        val remainingMs = entry.expiresAtMs - clock()
        if (remainingMs <= refreshMarginMs) {
            entries.remove(key)
            return null
        }
        entry
    }

    fun put(
        key: Key,
        response: VoiceProtocol.PermitResponse,
    ): Entry? = synchronized(lock) {
        if (!response.reusable || response.permit.isBlank() || response.ttlMs <= 0L) {
            return null
        }
        val entry =
            Entry(
                permit = response.permit,
                expiresAtMs = clock() + response.ttlMs,
                maxDurationMs = response.maxDurationMs,
            )
        entries[key] = entry
        entry
    }

    fun invalidate(key: Key) = synchronized(lock) {
        entries.remove(key)
    }

    fun invalidateIfMatches(
        key: Key,
        permit: String,
    ) = synchronized(lock) {
        if (entries[key]?.permit == permit) {
            entries.remove(key)
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
    }
}
