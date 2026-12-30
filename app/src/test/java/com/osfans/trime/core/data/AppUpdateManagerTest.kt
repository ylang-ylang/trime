/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

private fun sha256HexOf(bytes: ByteArray): String = MessageDigest
    .getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { String.format(Locale.US, "%02x", it) }

private fun manifestJson(
    versionCode: Int,
    versionName: String,
    apkName: String,
    apkUrl: String,
    sha256: String,
    size: Long,
    mirrorUrls: List<String> = emptyList(),
    notes: String = "Test notes",
): String {
    val mirrors = mirrorUrls.joinToString(",") { "\"$it\"" }
    return """
        {
          "versionCode": $versionCode,
          "versionName": "$versionName",
          "apkName": "$apkName",
          "apkUrl": "$apkUrl",
          "mirrorUrls": [$mirrors],
          "sha256": "$sha256",
          "size": $size,
          "notes": "$notes"
        }
    """.trimIndent()
}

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

        Given("SHA-256 verification and APK filename sanitization") {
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

            When("sanitizing untrusted apkName values") {
                Then("path traversal is stripped and fallback name is applied safely") {
                    AppUpdateProtocol.sanitizeApkFileName("../../../etc/passwd") shouldBe "passwd.apk"
                    AppUpdateProtocol.sanitizeApkFileName("..") shouldBe "trime-update.apk"
                    AppUpdateProtocol.sanitizeApkFileName("   ") shouldBe "trime-update.apk"
                    AppUpdateProtocol.sanitizeApkFileName(
                        "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk",
                    ) shouldBe "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk"
                }
            }
        }

        Given("manifest resolution with direct download URL first and GitHub API fallback") {
            val rawManifest =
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
                                AppUpdateProtocol.LATEST_MANIFEST_URL -> rawManifest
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
                                manifestAssetUrl -> rawManifest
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

        Given("pure dual-source selection via AppUpdateProtocol.selectBestUpdate") {
            val githubSource = AppUpdateProtocol.DEFAULT_RELEASE_SOURCES[0]
            val cnbSource = AppUpdateProtocol.DEFAULT_RELEASE_SOURCES[1]
            val shaA = "a".repeat(64)
            val shaB = "b".repeat(64)

            When("same versionCode and matching sha256 (ignoring case) arrive at different latencies") {
                val selected =
                    AppUpdateProtocol.selectBestUpdate(
                        listOf(
                            SourceFetchResult(
                                source = githubSource,
                                manifest =
                                UpdateManifest(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkName = "trime-11.apk",
                                    apkUrl = "https://github.com/ylang-ylang/trime/releases/download/v11/trime-11.apk",
                                    mirrorUrls = listOf("https://cnb.cool/csylang/trime-releases/-/releases/download/v11/trime-11.apk"),
                                    sha256 = shaA.uppercase(),
                                ),
                                latencyMs = 450L,
                            ),
                            SourceFetchResult(
                                source = cnbSource,
                                manifest =
                                UpdateManifest(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkName = "trime-11.apk",
                                    apkUrl = "https://cnb.cool/csylang/trime-releases/-/releases/download/v11/trime-11.apk",
                                    mirrorUrls = listOf("https://extra-mirror.example.com/trime-11.apk"),
                                    sha256 = shaA,
                                ),
                                latencyMs = 80L,
                            ),
                        ),
                    )

                Then("picks lower-latency CNB as primary and chains matching GitHub + primary mirrorUrls deduplicated") {
                    selected shouldNotBe null
                    selected!!.source.id shouldBe "cnb"
                    selected.downloadUrls shouldBe
                        listOf(
                            "https://cnb.cool/csylang/trime-releases/-/releases/download/v11/trime-11.apk",
                            "https://github.com/ylang-ylang/trime/releases/download/v11/trime-11.apk",
                            "https://extra-mirror.example.com/trime-11.apk",
                        )
                }
            }

            When("same versionCode has different sha256 across sources") {
                val selected =
                    AppUpdateProtocol.selectBestUpdate(
                        listOf(
                            SourceFetchResult(
                                source = cnbSource,
                                manifest =
                                UpdateManifest(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkUrl = "https://cnb.cool/csylang/trime-releases/-/releases/download/v11/trime-11.apk",
                                    sha256 = shaA,
                                ),
                                latencyMs = 60L,
                            ),
                            SourceFetchResult(
                                source = githubSource,
                                manifest =
                                UpdateManifest(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkUrl = "https://github.com/ylang-ylang/trime/releases/download/v11/trime-11.apk",
                                    sha256 = shaB,
                                ),
                                latencyMs = 200L,
                            ),
                        ),
                    )

                Then("mismatched sha256 source URL is NOT mixed into fallback downloadUrls") {
                    selected shouldNotBe null
                    selected!!.source.id shouldBe "cnb"
                    selected.downloadUrls shouldBe
                        listOf("https://cnb.cool/csylang/trime-releases/-/releases/download/v11/trime-11.apk")
                }
            }

            When("a faster source serves an older versionCode than a slower source") {
                val selected =
                    AppUpdateProtocol.selectBestUpdate(
                        listOf(
                            SourceFetchResult(
                                source = cnbSource,
                                manifest =
                                UpdateManifest(
                                    versionCode = 20261111,
                                    versionName = "3.3.13-ylang.10",
                                    apkUrl = "https://cnb.cool/csylang/trime-releases/-/releases/download/v10/trime-10.apk",
                                    sha256 = shaA,
                                ),
                                latencyMs = 30L,
                            ),
                            SourceFetchResult(
                                source = githubSource,
                                manifest =
                                UpdateManifest(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkUrl = "https://github.com/ylang-ylang/trime/releases/download/v11/trime-11.apk",
                                    sha256 = shaB,
                                ),
                                latencyMs = 800L,
                            ),
                        ),
                    )

                Then("highest versionCode wins and older version URL is excluded") {
                    selected shouldNotBe null
                    selected!!.source.id shouldBe "github"
                    selected.manifest.versionCode shouldBe 20261112
                    selected.downloadUrls shouldBe
                        listOf("https://github.com/ylang-ylang/trime/releases/download/v11/trime-11.apk")
                }
            }
        }

        Given("concurrent manifest racing with OkHttp MockWebServer") {
            val apkBytes = "trime-wanxiang-ylang-11-apk".toByteArray()
            val sha = sha256HexOf(apkBytes)
            val apkName = "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk"

            When("fast mirror responds immediately and slow mirror stalls for 3s") {
                val fastServer = MockWebServer()
                val slowServer = MockWebServer()
                fastServer.start()
                slowServer.start()
                try {
                    val fastApkUrl = fastServer.url("/$apkName").toString()
                    val slowApkUrl = slowServer.url("/$apkName").toString()
                    fastServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                manifestJson(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkName = apkName,
                                    apkUrl = fastApkUrl,
                                    sha256 = sha,
                                    size = apkBytes.size.toLong(),
                                ),
                            ),
                    )
                    slowServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setHeadersDelay(3_000L, TimeUnit.MILLISECONDS)
                            .setBody(
                                manifestJson(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkName = apkName,
                                    apkUrl = slowApkUrl,
                                    sha256 = sha,
                                    size = apkBytes.size.toLong(),
                                ),
                            ),
                    )

                    val sources =
                        listOf(
                            ReleaseSource("github", "GitHub", slowServer.url("/update-manifest.json").toString()),
                            ReleaseSource("cnb", "CNB 国内镜像", fastServer.url("/update-manifest.json").toString()),
                        )

                    val startNs = System.nanoTime()
                    val selected =
                        runBlocking {
                            AppUpdateManager.resolveLatestUpdate(
                                releaseSources = sources,
                                apiFallbackUrl = null,
                                client = OkHttpClient(),
                                graceWindowMs = 300L,
                                allowLoopbackHttp = true,
                            )
                        }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

                    Then("grace window cuts off the slow source far below 3s and picks the fast mirror") {
                        selected.source.id shouldBe "cnb"
                        selected.manifest.versionCode shouldBe 20261112
                        selected.downloadUrls shouldBe listOf(fastApkUrl)
                        elapsedMs shouldBeLessThan 1_500L
                    }
                } finally {
                    fastServer.shutdown()
                    slowServer.shutdown()
                }
            }

            When("fast mirror serves older version while slower mirror serves newer version within grace window") {
                val fastOldServer = MockWebServer()
                val slowNewServer = MockWebServer()
                fastOldServer.start()
                slowNewServer.start()
                try {
                    val oldApkUrl = fastOldServer.url("/old.apk").toString()
                    val newApkUrl = slowNewServer.url("/$apkName").toString()
                    fastOldServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                manifestJson(
                                    versionCode = 20261111,
                                    versionName = "3.3.13-ylang.10",
                                    apkName = "old.apk",
                                    apkUrl = oldApkUrl,
                                    sha256 = "c".repeat(64),
                                    size = 100L,
                                ),
                            ),
                    )
                    slowNewServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setHeadersDelay(120L, TimeUnit.MILLISECONDS)
                            .setBody(
                                manifestJson(
                                    versionCode = 20261112,
                                    versionName = "3.3.13-ylang.11",
                                    apkName = apkName,
                                    apkUrl = newApkUrl,
                                    sha256 = sha,
                                    size = apkBytes.size.toLong(),
                                ),
                            ),
                    )

                    val sources =
                        listOf(
                            ReleaseSource("cnb", "CNB 国内镜像", fastOldServer.url("/update-manifest.json").toString()),
                            ReleaseSource("github", "GitHub", slowNewServer.url("/update-manifest.json").toString()),
                        )

                    val selected =
                        runBlocking {
                            AppUpdateManager.resolveLatestUpdate(
                                releaseSources = sources,
                                apiFallbackUrl = null,
                                client = OkHttpClient(),
                                graceWindowMs = 1_500L,
                                allowLoopbackHttp = true,
                            )
                        }

                    Then("newer version wins over lower latency and older URL is not in fallback chain") {
                        selected.source.id shouldBe "github"
                        selected.manifest.versionCode shouldBe 20261112
                        selected.downloadUrls shouldBe listOf(newApkUrl)
                    }
                } finally {
                    fastOldServer.shutdown()
                    slowNewServer.shutdown()
                }
            }

            When("all direct release sources fail and GitHub Releases API fallback is available") {
                val server = MockWebServer()
                server.start()
                try {
                    val apkUrl = server.url("/releases/download/$apkName").toString()
                    val manifestAssetUrl = server.url("/releases/download/update-manifest.json").toString()
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                                "/direct-gh" -> MockResponse().setResponseCode(502)

                                "/direct-cnb" -> MockResponse().setResponseCode(503)

                                "/api/latest" ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(
                                            """
                                            {
                                              "tag_name": "v3.3.13-ylang.11",
                                              "assets": [
                                                {
                                                  "name": "update-manifest.json",
                                                  "size": 300,
                                                  "browser_download_url": "$manifestAssetUrl"
                                                }
                                              ]
                                            }
                                            """.trimIndent(),
                                        )

                                "/releases/download/update-manifest.json" ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(
                                            manifestJson(
                                                versionCode = 20261112,
                                                versionName = "3.3.13-ylang.11",
                                                apkName = apkName,
                                                apkUrl = apkUrl,
                                                sha256 = sha,
                                                size = apkBytes.size.toLong(),
                                            ),
                                        )

                                else -> MockResponse().setResponseCode(404)
                            }
                        }

                    val selected =
                        runBlocking {
                            AppUpdateManager.resolveLatestUpdate(
                                releaseSources =
                                listOf(
                                    ReleaseSource("github", "GitHub", server.url("/direct-gh").toString()),
                                    ReleaseSource("cnb", "CNB 国内镜像", server.url("/direct-cnb").toString()),
                                ),
                                apiFallbackUrl = server.url("/api/latest").toString(),
                                client = OkHttpClient(),
                                allowLoopbackHttp = true,
                            )
                        }

                    Then("it falls back to GitHub Releases API and resolves the update manifest") {
                        selected.source.id shouldBe "github-api"
                        selected.manifest.versionCode shouldBe 20261112
                        selected.downloadUrls shouldBe listOf(apkUrl)
                    }
                } finally {
                    server.shutdown()
                }
            }
        }

        Given("APK atomic .part download with fallback and verified cache reuse") {
            val validApkBytes = "signed-trime-wanxiang-ylang-11-payload-bytes".toByteArray()
            val validSha = sha256HexOf(validApkBytes)
            val apkName = "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk"

            When("primary returns HTTP 500 and secondary returns valid APK") {
                val server = MockWebServer()
                server.start()
                val tempDir = Files.createTempDirectory("trime-upd-500-").toFile()
                try {
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                                "/primary.apk" -> MockResponse().setResponseCode(500)

                                "/fallback.apk" ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(Buffer().write(validApkBytes))

                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    val manifest =
                        UpdateManifest(
                            versionCode = 20261112,
                            versionName = "3.3.13-ylang.11",
                            apkName = apkName,
                            apkUrl = server.url("/primary.apk").toString(),
                            sha256 = validSha,
                            size = validApkBytes.size.toLong(),
                        )

                    val downloaded =
                        runBlocking {
                            AppUpdateManager.downloadApkToDir(
                                updatesDir = tempDir,
                                manifest = manifest,
                                downloadUrls =
                                listOf(
                                    server.url("/primary.apk").toString(),
                                    server.url("/fallback.apk").toString(),
                                ),
                                client = OkHttpClient(),
                                allowLoopbackHttp = true,
                            )
                        }

                    Then("it cleans .part, falls back automatically, and promotes the verified APK") {
                        downloaded.name shouldBe apkName
                        downloaded.readBytes() shouldBe validApkBytes
                        File(tempDir, "$apkName.part").exists() shouldBe false
                        server.requestCount shouldBe 2
                    }
                } finally {
                    tempDir.deleteRecursively()
                    server.shutdown()
                }
            }

            When("primary serves tampered bytes (SHA-256 mismatch) and secondary serves valid APK") {
                val server = MockWebServer()
                server.start()
                val tempDir = Files.createTempDirectory("trime-upd-tamper-").toFile()
                try {
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                                "/tampered.apk" ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(Buffer().write("corrupted-evil-bytes".toByteArray()))

                                "/good.apk" ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(Buffer().write(validApkBytes))

                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    val manifest =
                        UpdateManifest(
                            versionCode = 20261112,
                            versionName = "3.3.13-ylang.11",
                            apkName = apkName,
                            apkUrl = server.url("/tampered.apk").toString(),
                            sha256 = validSha,
                            size = validApkBytes.size.toLong(),
                        )

                    val downloaded =
                        runBlocking {
                            AppUpdateManager.downloadApkToDir(
                                updatesDir = tempDir,
                                manifest = manifest,
                                downloadUrls =
                                listOf(
                                    server.url("/tampered.apk").toString(),
                                    server.url("/good.apk").toString(),
                                ),
                                client = OkHttpClient(),
                                allowLoopbackHttp = true,
                            )
                        }

                    Then("tampered .part is deleted immediately and secondary succeeds with verified bytes") {
                        downloaded.readBytes() shouldBe validApkBytes
                        File(tempDir, "$apkName.part").exists() shouldBe false
                        server.requestCount shouldBe 2
                    }
                } finally {
                    tempDir.deleteRecursively()
                    server.shutdown()
                }
            }

            When("a verified APK is already cached in updatesDir") {
                val server = MockWebServer()
                server.start()
                val tempDir = Files.createTempDirectory("trime-upd-cache-").toFile()
                try {
                    val cached = File(tempDir, apkName)
                    cached.writeBytes(validApkBytes)

                    val manifest =
                        UpdateManifest(
                            versionCode = 20261112,
                            versionName = "3.3.13-ylang.11",
                            apkName = apkName,
                            apkUrl = server.url("/should-not-be-requested.apk").toString(),
                            sha256 = validSha,
                            size = validApkBytes.size.toLong(),
                        )

                    val reused =
                        runBlocking {
                            AppUpdateManager.downloadApkToDir(
                                updatesDir = tempDir,
                                manifest = manifest,
                                downloadUrls = listOf(server.url("/should-not-be-requested.apk").toString()),
                                client = OkHttpClient(),
                                allowLoopbackHttp = true,
                            )
                        }

                    Then("it reuses the cached file immediately without making any HTTP request") {
                        reused.absolutePath shouldBe cached.absolutePath
                        reused.readBytes() shouldBe validApkBytes
                        server.requestCount shouldBe 0
                    }
                } finally {
                    tempDir.deleteRecursively()
                    server.shutdown()
                }
            }

            When("a corrupted APK is cached in updatesDir") {
                val server = MockWebServer()
                server.start()
                val tempDir = Files.createTempDirectory("trime-upd-badcache-").toFile()
                try {
                    File(tempDir, apkName).writeBytes("stale-corrupted-apk".toByteArray())
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(Buffer().write(validApkBytes)),
                    )
                    val manifest =
                        UpdateManifest(
                            versionCode = 20261112,
                            versionName = "3.3.13-ylang.11",
                            apkName = apkName,
                            apkUrl = server.url("/fresh.apk").toString(),
                            sha256 = validSha,
                            size = validApkBytes.size.toLong(),
                        )

                    val fresh =
                        runBlocking {
                            AppUpdateManager.downloadApkToDir(
                                updatesDir = tempDir,
                                manifest = manifest,
                                downloadUrls = listOf(server.url("/fresh.apk").toString()),
                                client = OkHttpClient(),
                                allowLoopbackHttp = true,
                            )
                        }

                    Then("corrupted cache is discarded and a fresh verified APK is downloaded") {
                        fresh.readBytes() shouldBe validApkBytes
                        server.requestCount shouldBe 1
                    }
                } finally {
                    tempDir.deleteRecursively()
                    server.shutdown()
                }
            }
        }

        Given("AppUpdateManager default OkHttp timeout and grace-window configuration") {
            When("building check and download clients") {
                val checkClient = AppUpdateManager.buildCheckClient()
                val downloadClient = AppUpdateManager.buildDownloadClient()

                Then("timeouts and redirect flags match the dual-source contract") {
                    AppUpdateManager.COMPARISON_GRACE_WINDOW_MS shouldBe 2_500L
                    checkClient.connectTimeoutMillis shouldBe 8_000
                    checkClient.readTimeoutMillis shouldBe 8_000
                    checkClient.callTimeoutMillis shouldBe 10_000
                    checkClient.followRedirects shouldBe true
                    checkClient.followSslRedirects shouldBe true

                    downloadClient.connectTimeoutMillis shouldBe 10_000
                    downloadClient.readTimeoutMillis shouldBe 60_000
                    downloadClient.callTimeoutMillis shouldBe 0
                    downloadClient.followRedirects shouldBe true
                    downloadClient.followSslRedirects shouldBe true
                }
            }
        }
    })
