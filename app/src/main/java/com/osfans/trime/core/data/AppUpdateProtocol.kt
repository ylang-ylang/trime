/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

@Serializable
data class UpdateManifest(
    val versionCode: Int = 0,
    val versionName: String,
    val apkName: String = "",
    val apkUrl: String,
    val mirrorUrls: List<String> = emptyList(),
    val sha256: String = "",
    val size: Long = 0L,
    val notes: String = "",
)

data class ReleaseSource(
    val id: String,
    val label: String,
    val manifestUrl: String,
)

data class SourceFetchResult(
    val source: ReleaseSource,
    val manifest: UpdateManifest? = null,
    val latencyMs: Long = 0L,
    val error: String? = null,
)

data class SelectedUpdate(
    val source: ReleaseSource,
    val manifest: UpdateManifest,
    val latencyMs: Long,
    val downloadUrls: List<String>,
)

@Serializable
data class GitHubAssetDto(
    val name: String,
    val size: Long = 0L,
    @SerialName("browser_download_url")
    val browserDownloadUrl: String,
    val digest: String? = null,
)

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String,
    val name: String = "",
    val body: String = "",
    @SerialName("html_url")
    val htmlUrl: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

object AppUpdateProtocol {
    const val MANIFEST_ASSET_NAME = "update-manifest.json"
    const val DEFAULT_APK_FILE_NAME = "trime-update.apk"
    const val GITHUB_MANIFEST_URL =
        "https://github.com/ylang-ylang/trime/releases/latest/download/$MANIFEST_ASSET_NAME"
    const val CNB_MANIFEST_URL =
        "https://cnb.cool/csylang/trime-releases/-/releases/latest/download/$MANIFEST_ASSET_NAME"
    const val LATEST_MANIFEST_URL = GITHUB_MANIFEST_URL
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/ylang-ylang/trime/releases/latest"

    val DEFAULT_RELEASE_SOURCES: List<ReleaseSource> =
        listOf(
            ReleaseSource(
                id = "github",
                label = "GitHub",
                manifestUrl = GITHUB_MANIFEST_URL,
            ),
            ReleaseSource(
                id = "cnb",
                label = "CNB 国内镜像",
                manifestUrl = CNB_MANIFEST_URL,
            ),
        )

    private const val PREFERRED_ABI = "arm64-v8a"
    private val VERSION_NUMBER_REGEX = Regex("\\d+")
    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    fun parseRelease(rawJson: String): GitHubReleaseDto = json.decodeFromString<GitHubReleaseDto>(rawJson)

    fun parseManifest(rawJson: String): UpdateManifest = json.decodeFromString<UpdateManifest>(rawJson)

    fun isValidApkUrl(
        rawUrl: String,
        allowLoopbackHttp: Boolean = false,
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri =
            try {
                URI(trimmed)
            } catch (_: Exception) {
                return false
            }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        val host = uri.host?.lowercase(Locale.US)?.trim().orEmpty()
        if (host.isEmpty()) return false
        if (scheme == "https") return true
        if (allowLoopbackHttp && scheme == "http") {
            return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
        }
        return false
    }

    fun isManifestValid(
        manifest: UpdateManifest,
        allowLoopbackHttp: Boolean = false,
    ): Boolean {
        if (manifest.versionCode <= 0) return false
        if (manifest.versionName.isBlank()) return false
        if (!isValidApkUrl(manifest.apkUrl, allowLoopbackHttp)) return false
        val sha = manifest.sha256.trim()
        if (sha.isNotEmpty() && !SHA256_HEX_REGEX.matches(sha)) return false
        return true
    }

    /**
     * Pure selection across concurrently fetched release sources:
     * 1. Keep only valid manifests (`versionCode > 0`, non-blank `versionName`, valid `apkUrl`,
     *    and 64-hex `sha256` when present).
     * 2. Prefer the highest `versionCode` (never downgrade to an older version even if faster).
     * 3. Among sources serving the highest `versionCode`, pick lowest `latencyMs` as primary.
     * 4. Build ordered download URLs: `[primary apkUrl]` + other sources with identical
     *    `versionCode` and non-empty matching `sha256` (case-insensitive, sorted by `latencyMs`
     *    ascending) + primary manifest's `mirrorUrls`, filtered and deduplicated in order.
     */
    fun selectBestUpdate(
        results: List<SourceFetchResult>,
        allowLoopbackHttp: Boolean = false,
    ): SelectedUpdate? {
        val validWithIndex =
            results.mapIndexedNotNull { index, result ->
                val manifest = result.manifest
                if (result.error == null &&
                    manifest != null &&
                    isManifestValid(manifest, allowLoopbackHttp)
                ) {
                    index to
                        result.copy(
                            manifest = manifest.copy(sha256 = manifest.sha256.trim().lowercase(Locale.US)),
                            latencyMs = result.latencyMs.coerceAtLeast(0L),
                        )
                } else {
                    null
                }
            }
        if (validWithIndex.isEmpty()) return null

        val maxVersionCode = validWithIndex.maxOf { (_, item) -> item.manifest!!.versionCode }
        val topCandidates =
            validWithIndex
                .filter { (_, item) -> item.manifest!!.versionCode == maxVersionCode }
                .sortedWith(
                    compareBy<Pair<Int, SourceFetchResult>> { it.second.latencyMs }.thenBy { it.first },
                ).map { it.second }

        val winner = topCandidates.first()
        val winnerManifest = winner.manifest!!
        val winnerSha = winnerManifest.sha256

        val downloadUrls =
            buildList {
                add(winnerManifest.apkUrl.trim())
                if (winnerSha.isNotEmpty()) {
                    for (candidate in topCandidates.drop(1)) {
                        val candidateManifest = candidate.manifest!!
                        if (candidateManifest.versionCode == winnerManifest.versionCode &&
                            candidateManifest.sha256.equals(winnerSha, ignoreCase = true)
                        ) {
                            add(candidateManifest.apkUrl.trim())
                        }
                    }
                }
                for (mirrorUrl in winnerManifest.mirrorUrls) {
                    add(mirrorUrl.trim())
                }
            }.filter { isValidApkUrl(it, allowLoopbackHttp) }
                .distinct()

        if (downloadUrls.isEmpty()) return null

        return SelectedUpdate(
            source = winner.source,
            manifest = winnerManifest,
            latencyMs = winner.latencyMs,
            downloadUrls = downloadUrls,
        )
    }

    fun sanitizeApkFileName(raw: String): String {
        val cleaned =
            raw
                .trim()
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trim('.', '_')
        val safe = cleaned.ifBlank { DEFAULT_APK_FILE_NAME }
        return if (safe.endsWith(".apk", ignoreCase = true)) safe else "$safe.apk"
    }

    /**
     * Resolves the latest [UpdateManifest], preferring the direct release download URL
     * (which avoids GitHub REST API's 60 req/hr unauthenticated rate limit) and falling
     * back to the GitHub Releases API only when direct retrieval fails.
     */
    fun resolveLatestManifest(
        fetchText: (url: String, accept: String?) -> String,
        directManifestUrl: String = LATEST_MANIFEST_URL,
        releaseApiUrl: String = LATEST_RELEASE_API_URL,
        noApkAssetMessage: String = "No installable APK found in latest release",
        onDirectFailure: ((Throwable) -> Unit)? = null,
    ): UpdateManifest {
        val directResult =
            runCatching {
                val manifestJson = fetchText(directManifestUrl, null)
                parseManifest(manifestJson).also { parsed ->
                    if (buildDownloadCandidates(parsed).isEmpty()) {
                        throw IOException(noApkAssetMessage)
                    }
                }
            }
        directResult.exceptionOrNull()?.let { e ->
            if (e is CancellationException) throw e
            onDirectFailure?.invoke(e)
        }
        directResult.getOrNull()?.let { return it }

        val releaseJson =
            fetchText(
                releaseApiUrl,
                "application/vnd.github+json",
            )
        val release = parseRelease(releaseJson)
        return findManifestAsset(release)?.let { asset ->
            val manifestJson = fetchText(asset.browserDownloadUrl, null)
            parseManifest(manifestJson)
        }
            ?: fallbackManifestFromRelease(release)
            ?: throw IOException(noApkAssetMessage)
    }

    fun findManifestAsset(release: GitHubReleaseDto): GitHubAssetDto? = release.assets.firstOrNull { it.name == MANIFEST_ASSET_NAME }

    fun fallbackManifestFromRelease(
        release: GitHubReleaseDto,
        preferredAbi: String = PREFERRED_ABI,
    ): UpdateManifest? {
        val apkAssets = release.assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val apkAsset =
            apkAssets.firstOrNull { it.name.contains(preferredAbi, ignoreCase = true) }
                ?: apkAssets.firstOrNull()
                ?: return null
        val sha256 =
            apkAsset.digest
                ?.trim()
                ?.removePrefix("sha256:")
                ?.takeIf { SHA256_HEX_REGEX.matches(it) }
                ?.lowercase(Locale.US)
                .orEmpty()
        return UpdateManifest(
            versionCode = 0,
            versionName = release.tagName.trim().removePrefix("v"),
            apkName = apkAsset.name,
            apkUrl = apkAsset.browserDownloadUrl,
            mirrorUrls = emptyList(),
            sha256 = sha256,
            size = apkAsset.size,
            notes = release.body.trim(),
        )
    }

    fun isNewerVersion(
        remote: UpdateManifest,
        localVersionCode: Int,
        localVersionName: String,
    ): Boolean {
        if (remote.versionCode > 0) {
            return remote.versionCode > localVersionCode
        }
        return compareVersionNames(remote.versionName, localVersionName) > 0
    }

    internal fun compareVersionNames(
        remoteVersionName: String,
        localVersionName: String,
    ): Int {
        val remoteParts = extractVersionParts(remoteVersionName)
        val localParts = extractVersionParts(localVersionName)
        val count = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until count) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }

    private fun extractVersionParts(versionName: String): List<Int> = VERSION_NUMBER_REGEX
        .findAll(versionName)
        .mapNotNull { it.value.toIntOrNull() }
        .toList()

    fun buildDownloadCandidates(
        manifest: UpdateManifest,
        allowLoopbackHttp: Boolean = false,
    ): List<String> = (manifest.mirrorUrls + manifest.apkUrl)
        .map { it.trim() }
        .filter { isValidApkUrl(it, allowLoopbackHttp) }
        .distinct()

    fun isChecksumMatch(
        actualHex: String,
        expectedHex: String,
    ): Boolean {
        val expected = expectedHex.trim()
        if (!SHA256_HEX_REGEX.matches(expected)) return false
        return actualHex.trim().equals(expected, ignoreCase = true)
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    fun isFileChecksumValid(
        file: File,
        expectedHex: String,
    ): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val expected = expectedHex.trim()
        if (!SHA256_HEX_REGEX.matches(expected)) return false
        return isChecksumMatch(sha256Hex(file), expected)
    }
}
