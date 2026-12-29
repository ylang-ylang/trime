/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.io.IOException

class AppUpdateManagerTest :
    BehaviorSpec({
        Given("an update-manifest.json payload") {
            val raw =
                """
                {
                  "versionCode": 20261106,
                  "versionName": "3.3.13-ylang.5",
                  "apkName": "com.osfans.trime.ylang-3.3.13-ylang.5-arm64-v8a-release-signed.apk",
                  "apkUrl": "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.5/app.apk",
                  "mirrorUrls": [
                    "https://mirror.example.com/app.apk",
                    "http://insecure.example.com/app.apk",
                    "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.5/app.apk"
                  ],
                  "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                  "size": 34500000,
                  "notes": "In-app self-updater",
                  "extraUnknownField": true
                }
                """.trimIndent()

            When("parsed with AppUpdateProtocol.parseManifest") {
                val manifest = AppUpdateProtocol.parseManifest(raw)

                Then("all core fields are decoded and unknown keys ignored") {
                    manifest.versionCode shouldBe 20261106
                    manifest.versionName shouldBe "3.3.13-ylang.5"
                    manifest.size shouldBe 34500000L
                    manifest.notes shouldBe "In-app self-updater"
                }

                Then("download candidates prioritize HTTPS mirrors, drop HTTP, and deduplicate") {
                    AppUpdateProtocol.buildDownloadCandidates(manifest) shouldBe
                        listOf(
                            "https://mirror.example.com/app.apk",
                            "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.5/app.apk",
                        )
                }

                Then("versionCode comparison detects newer, equal, and older versions") {
                    AppUpdateProtocol.isNewerVersion(manifest, 20261105, "3.3.13-ylang.4") shouldBe true
                    AppUpdateProtocol.isNewerVersion(manifest, 20261106, "3.3.13-ylang.5") shouldBe false
                    AppUpdateProtocol.isNewerVersion(manifest, 20261107, "3.3.13-ylang.6") shouldBe false
                }
            }
        }

        Given("a GitHub release without update-manifest.json") {
            val releaseJson =
                """
                {
                  "tag_name": "v3.3.13-ylang.6",
                  "name": "v3.3.13-ylang.6",
                  "body": "Bug fixes",
                  "assets": [
                    {
                      "name": "other.zip",
                      "size": 100,
                      "browser_download_url": "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.6/other.zip"
                    },
                    {
                      "name": "com.osfans.trime.ylang-3.3.13-ylang.6-arm64-v8a-release-signed.apk",
                      "size": 34600000,
                      "browser_download_url": "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.6/app-arm64-v8a.apk",
                      "digest": "sha256:abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
                    }
                  ]
                }
                """.trimIndent()

            When("resolved via fallbackManifestFromRelease") {
                val release = AppUpdateProtocol.parseRelease(releaseJson)
                val manifest = AppUpdateProtocol.fallbackManifestFromRelease(release)

                Then("it selects the arm64-v8a APK, parses digest, and compares versionName") {
                    manifest shouldNotBe null
                    manifest!!.versionName shouldBe "3.3.13-ylang.6"
                    manifest.sha256 shouldBe "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
                    AppUpdateProtocol.isNewerVersion(manifest, 20261106, "3.3.13-ylang.5") shouldBe true
                    AppUpdateProtocol.isNewerVersion(manifest, 20261106, "3.3.13-ylang.6") shouldBe false
                    AppUpdateProtocol.isNewerVersion(manifest, 20261106, "3.3.13-ylang.7") shouldBe false
                }
            }
        }

        Given("SHA-256 verification") {
            val expected = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

            When("hashes match regardless of case") {
                Then("verification succeeds") {
                    AppUpdateProtocol.isChecksumMatch(expected.uppercase(), expected) shouldBe true
                }
            }

            When("hashes mismatch or expected is blank/malformed") {
                Then("verification fails") {
                    AppUpdateProtocol.isChecksumMatch("deadbeef", expected) shouldBe false
                    AppUpdateProtocol.isChecksumMatch(expected, "") shouldBe false
                    AppUpdateProtocol.isChecksumMatch(expected, "short") shouldBe false
                }
            }
        }

        Given("manifest resolution with direct download URL first and GitHub API fallback") {
            val manifestJson =
                """
                {
                  "versionCode": 20261110,
                  "versionName": "3.3.13-ylang.9",
                  "apkName": "com.osfans.trime.ylang-3.3.13-ylang.9-arm64-v8a-release-signed.apk",
                  "apkUrl": "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.9/app.apk",
                  "mirrorUrls": [],
                  "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                  "size": 34800000,
                  "notes": "Direct manifest"
                }
                """.trimIndent()
            val releaseJsonWithManifest =
                """
                {
                  "tag_name": "v3.3.13-ylang.9",
                  "assets": [
                    {
                      "name": "update-manifest.json",
                      "size": 500,
                      "browser_download_url": "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.9/update-manifest.json"
                    }
                  ]
                }
                """.trimIndent()
            val releaseJsonWithoutManifest =
                """
                {
                  "tag_name": "v3.3.13-ylang.9",
                  "body": "API fallback release",
                  "assets": [
                    {
                      "name": "com.osfans.trime.ylang-3.3.13-ylang.9-arm64-v8a-release-signed.apk",
                      "size": 34800000,
                      "browser_download_url": "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.9/app.apk",
                      "digest": "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                    }
                  ]
                }
                """.trimIndent()

            When("direct manifest fetch succeeds") {
                val requestedUrls = mutableListOf<String>()
                val manifest =
                    AppUpdateProtocol.resolveLatestManifest(
                        fetchText = { url, _ ->
                            requestedUrls += url
                            when (url) {
                                AppUpdateProtocol.LATEST_MANIFEST_URL -> manifestJson
                                else -> error("Unexpected fallback URL: $url")
                            }
                        },
                    )

                Then("it returns the manifest without calling the GitHub Releases API") {
                    requestedUrls shouldBe listOf(AppUpdateProtocol.LATEST_MANIFEST_URL)
                    manifest.versionCode shouldBe 20261110
                    manifest.versionName shouldBe "3.3.13-ylang.9"
                }
            }

            When("direct manifest fetch fails with HTTP error") {
                val manifestAssetUrl =
                    "https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.9/update-manifest.json"
                val requestedUrls = mutableListOf<String>()
                var directFailure: Throwable? = null
                val manifest =
                    AppUpdateProtocol.resolveLatestManifest(
                        fetchText = { url, _ ->
                            requestedUrls += url
                            when (url) {
                                AppUpdateProtocol.LATEST_MANIFEST_URL -> throw IOException("HTTP 404")
                                AppUpdateProtocol.LATEST_RELEASE_API_URL -> releaseJsonWithManifest
                                manifestAssetUrl -> manifestJson
                                else -> error("Unexpected URL: $url")
                            }
                        },
                        onDirectFailure = { directFailure = it },
                    )

                Then("it falls back to the GitHub Releases API and fetches the manifest asset") {
                    directFailure shouldNotBe null
                    requestedUrls shouldBe
                        listOf(
                            AppUpdateProtocol.LATEST_MANIFEST_URL,
                            AppUpdateProtocol.LATEST_RELEASE_API_URL,
                            manifestAssetUrl,
                        )
                    manifest.versionCode shouldBe 20261110
                    manifest.versionName shouldBe "3.3.13-ylang.9"
                }
            }

            When("direct manifest fetch returns invalid JSON and the API release has no manifest asset") {
                val requestedUrls = mutableListOf<String>()
                val manifest =
                    AppUpdateProtocol.resolveLatestManifest(
                        fetchText = { url, _ ->
                            requestedUrls += url
                            when (url) {
                                AppUpdateProtocol.LATEST_MANIFEST_URL -> "<html>not json</html>"
                                AppUpdateProtocol.LATEST_RELEASE_API_URL -> releaseJsonWithoutManifest
                                else -> error("Unexpected URL: $url")
                            }
                        },
                    )

                Then("it falls back to the GitHub Releases API APK asset metadata") {
                    requestedUrls shouldBe
                        listOf(
                            AppUpdateProtocol.LATEST_MANIFEST_URL,
                            AppUpdateProtocol.LATEST_RELEASE_API_URL,
                        )
                    manifest.versionName shouldBe "3.3.13-ylang.9"
                    manifest.notes shouldBe "API fallback release"
                }
            }
        }
    })
