/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.io.File

class DataManagerThemeCacheTest :
    BehaviorSpec({
        Given("synced asset paths from DataDiff") {
            When("theme source or custom patch files change") {
                val themeIds =
                    extractAffectedThemeIds(
                        listOf(
                            "shared/tongwenfeng.trime.yaml",
                            "shared/tongwenfeng.trime.custom.yaml",
                            "shared/trime.yaml",
                            "shared/wanxiang.schema.yaml",
                            "shared/lua/session_context_reranker.lua",
                        ),
                    )

                Then("only affected theme ids are extracted") {
                    themeIds shouldBe setOf("tongwenfeng.trime", "trime")
                }
            }

            When("purging stale deployed theme caches in stagingDir") {
                val root =
                    File.createTempFile("trime-cache-test", "").apply {
                        delete()
                        mkdirs()
                        deleteOnExit()
                    }
                val userDir = File(root, "rime").apply { mkdirs() }
                val stagingDir = File(userDir, "build").apply { mkdirs() }
                val staleThemeCache = File(stagingDir, "tongwenfeng.trime.yaml").apply { writeText("old") }
                val schemaBuildCache = File(stagingDir, "wanxiang.schema.yaml").apply { writeText("keep") }
                val grammarModel = File(userDir, "wanxiang-lts-zh-hans.gram").apply { writeText("keep") }
                val userDbDir = File(userDir, "wanxiang.userdb").apply { mkdirs() }
                val userDbFile = File(userDbDir, "CURRENT").apply { writeText("keep") }

                val purged =
                    purgeStaleThemeCaches(
                        stagingDir,
                        listOf("shared/tongwenfeng.trime.yaml", "shared/wanxiang.schema.yaml"),
                    )

                Then("the stale compiled theme YAML is deleted while schema caches, grammar model, and userdb remain intact") {
                    purged shouldContainExactly listOf(staleThemeCache)
                    staleThemeCache.exists() shouldBe false
                    schemaBuildCache.exists() shouldBe true
                    grammarModel.exists() shouldBe true
                    userDbFile.exists() shouldBe true
                }
            }
        }
    })
