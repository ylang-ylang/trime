/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
    private const val PREFERRED_ABI = "arm64-v8a"
    private val VERSION_NUMBER_REGEX = Regex("\\d+")

    val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    fun parseRelease(rawJson: String): GitHubReleaseDto = json.decodeFromString<GitHubReleaseDto>(rawJson)

    fun parseManifest(rawJson: String): UpdateManifest = json.decodeFromString<UpdateManifest>(rawJson)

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
