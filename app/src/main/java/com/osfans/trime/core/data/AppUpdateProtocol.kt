/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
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
    const val LATEST_MANIFEST_URL =
        "https://github.com/ylang-ylang/trime/releases/latest/download/$MANIFEST_ASSET_NAME"
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/ylang-ylang/trime/releases/latest"
    private const val PREFERRED_ABI = "arm64-v8a"
    private val VERSION_NUMBER_REGEX = Regex("\\d+")

    val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    fun parseRelease(rawJson: String): GitHubReleaseDto = json.decodeFromString<GitHubReleaseDto>(rawJson)

    fun parseManifest(rawJson: String): UpdateManifest = json.decodeFromString<UpdateManifest>(rawJson)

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
                ?.takeIf { it.length == 64 }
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

    fun buildDownloadCandidates(manifest: UpdateManifest): List<String> = (manifest.mirrorUrls + manifest.apkUrl)
        .map { it.trim() }
        .filter { it.startsWith("https://", ignoreCase = true) }
        .distinct()

    fun isChecksumMatch(
        actualHex: String,
        expectedHex: String,
    ): Boolean {
        val expected = expectedHex.trim()
        if (expected.length != 64) return false
        return actualHex.trim().equals(expected, ignoreCase = true)
    }
}
