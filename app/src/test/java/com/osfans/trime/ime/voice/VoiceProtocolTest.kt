/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class VoiceProtocolTest :
    BehaviorSpec({
        Given("server URL normalization and WebSocket conversion") {
            When("converting https and http URLs") {
                Then("trailing slashes are stripped and scheme maps to wss/ws") {
                    VoiceProtocol.normalizeBaseUrl("https://stt.cn.csylang.cn///") shouldBe "https://stt.cn.csylang.cn"
                    VoiceProtocol.toWebSocketUrl("https://stt.cn.csylang.cn/") shouldBe "wss://stt.cn.csylang.cn/v1/stream"
                    VoiceProtocol.toWebSocketUrl("http://127.0.0.1:8080/") shouldBe "ws://127.0.0.1:8080/v1/stream"
                    VoiceProtocol.healthUrl("   ") shouldBe "https://stt.cn.csylang.cn/health"
                    VoiceProtocol.permitsUrl("https://stt.cn.csylang.cn/") shouldBe "https://stt.cn.csylang.cn/v1/permits"
                    VoiceProtocol.dictateUrl("https://stt.cn.csylang.cn/") shouldBe "https://stt.cn.csylang.cn/v1/dictate"
                }
            }

            When("given an unsupported URL scheme") {
                Then("an IllegalArgumentException is thrown") {
                    shouldThrow<IllegalArgumentException> {
                        VoiceProtocol.normalizeBaseUrl("ftp://example.com")
                    }
                }
            }
        }

        Given("permit request builders") {
            When("building a reusable WS permit request with refine enabled") {
                val raw = VoiceProtocol.buildPermitRequest(mode = "ws", enableRefine = true)
                val obj = Json.parseToJsonElement(raw).jsonObject

                Then("it strictly matches protocol_version 3 and reusable=true") {
                    obj["sub"]?.jsonPrimitive?.content shouldBe "trime"
                    obj["purpose"]?.jsonPrimitive?.content shouldBe "dictation"
                    obj["protocol_version"]?.jsonPrimitive?.int shouldBe 3
                    obj["mode"]?.jsonPrimitive?.content shouldBe "ws"
                    obj["reusable"]?.jsonPrimitive?.boolean shouldBe true
                    obj["refine"]?.jsonPrimitive?.content shouldBe "session"
                    obj["language"]?.jsonPrimitive?.content shouldBe "zh"
                }
            }

            When("building an HTTP fallback permit request with refine disabled") {
                val raw = VoiceProtocol.buildPermitRequest(mode = "http", enableRefine = false)
                val obj = Json.parseToJsonElement(raw).jsonObject

                Then("it uses protocol_version 2, mode=http, refine=none, and omits reusable") {
                    obj["protocol_version"]?.jsonPrimitive?.int shouldBe 2
                    obj["mode"]?.jsonPrimitive?.content shouldBe "http"
                    obj["refine"]?.jsonPrimitive?.content shouldBe "none"
                    obj.containsKey("reusable") shouldBe false
                }
            }
        }

        Given("start frame encoding and hotword parsing") {
            When("parsing mixed-separator hotwords with duplicates and > 50 items") {
                val input =
                    buildString {
                        append("  同文输入法, 万象拼音，Rime、Trime\n")
                        append("同文输入法;  fcitx5；\r\n")
                        for (i in 1..60) {
                            append("热词$i,")
                        }
                    }
                val parsed = VoiceProtocol.parseHotwords(input)

                Then("it trims, deduplicates in order, and caps at 50 entries") {
                    parsed shouldHaveSize 50
                    parsed.take(5) shouldBe listOf("同文输入法", "万象拼音", "Rime", "Trime", "fcitx5")
                }
            }

            When("building a WS start frame with and without hotwords") {
                val withHotwords =
                    VoiceProtocol.buildStartFrame(
                        mode = "hold",
                        hotwords = listOf(" 万象 ", "万象", "", "同文"),
                    )
                val objWith = Json.parseToJsonElement(withHotwords).jsonObject

                val withoutHotwords = VoiceProtocol.buildStartFrame(mode = "tap", hotwords = emptyList())
                val objWithout = Json.parseToJsonElement(withoutHotwords).jsonObject

                Then("start frame matches protocol v2 fields") {
                    objWith["deck"]?.jsonPrimitive?.content shouldBe "start"
                    objWith["v"]?.jsonPrimitive?.int shouldBe 2
                    objWith["sample_rate"]?.jsonPrimitive?.int shouldBe 16000
                    objWith["codec"]?.jsonPrimitive?.content shouldBe "pcm16"
                    objWith["mode"]?.jsonPrimitive?.content shouldBe "hold"
                    objWith["language"]?.jsonPrimitive?.content shouldBe "zh"
                    objWith["hotwords"]?.jsonArray?.map { it.jsonPrimitive.content } shouldBe listOf("万象", "同文")

                    objWithout["mode"]?.jsonPrimitive?.content shouldBe "tap"
                    objWithout.containsKey("hotwords") shouldBe false
                }
            }
        }

        Given("server event parsing") {
            When("parsing ready, text, done, error, and unknown events") {
                Then("each deck variant decodes cleanly") {
                    VoiceProtocol.parseServerEvent("""{"deck":"ready","session_id":"s1","trace_id":"t1"}""") shouldBe
                        VoiceProtocol.ServerEvent.Ready(sessionId = "s1", traceId = "t1")

                    VoiceProtocol.parseServerEvent("""{"deck":"text","text":"你好世界","stable_len":2,"refined":false}""") shouldBe
                        VoiceProtocol.ServerEvent.Text(text = "你好世界", stableLen = 2, refined = false)

                    VoiceProtocol.parseServerEvent("""{"deck":"done"}""") shouldBe VoiceProtocol.ServerEvent.Done

                    VoiceProtocol.parseServerEvent("""{"deck":"error","code":"invalid_permit","message":"expired"}""") shouldBe
                        VoiceProtocol.ServerEvent.Error(code = "invalid_permit", message = "expired")

                    VoiceProtocol.parseServerEvent("""{"deck":"error","code":"permit_expired","message":"permit expired"}""") shouldBe
                        VoiceProtocol.ServerEvent.Error(code = "permit_expired", message = "permit expired")

                    VoiceProtocol.isPermitRejectedErrorCode("permit_expired") shouldBe true
                    VoiceProtocol.isPermitRejectedErrorCode("invalid_permit") shouldBe true
                    VoiceProtocol.isPermitRejectedErrorCode("internal_error") shouldBe false
                    VoiceProtocol.isPermitRejectedCloseCode(4001) shouldBe true
                    VoiceProtocol.isPermitRejectedCloseCode(4003) shouldBe true
                    VoiceProtocol.isPermitRejectedCloseCode(1000) shouldBe false

                    VoiceProtocol.parseServerEvent("""{"deck":"ping"}""") shouldBe
                        VoiceProtocol.ServerEvent.Unknown("ping")
                }
            }
        }

        Given("stable_len UTF-16 text splitting") {
            When("splitting text containing Chinese characters and surrogate-pair emoji") {
                // "你好" = 2 UTF-16 units, "😀" = 2 UTF-16 units, "世界" = 2 UTF-16 units (total length = 6)
                val text = "你好😀世界"

                Then("UTF-16 offsets align with Kotlin String.length and out-of-range values clamp safely") {
                    text.length shouldBe 6
                    VoiceProtocol.splitTextByStableLen(text, 4) shouldBe
                        VoiceProtocol.SplitVoiceText(stable = "你好😀", partial = "世界")
                    VoiceProtocol.splitTextByStableLen(text, 0) shouldBe
                        VoiceProtocol.SplitVoiceText(stable = "", partial = text)
                    VoiceProtocol.splitTextByStableLen(text, -5) shouldBe
                        VoiceProtocol.SplitVoiceText(stable = "", partial = text)
                    VoiceProtocol.splitTextByStableLen(text, 999) shouldBe
                        VoiceProtocol.SplitVoiceText(stable = text, partial = "")
                }
            }
        }

        Given("secret API token masking and subprotocol formatting") {
            When("masking tokens of various lengths") {
                Then("blank returns null, short tokens never reveal characters, and long tokens keep only last 4") {
                    VoiceProtocol.maskSecretToken("") shouldBe null
                    VoiceProtocol.maskSecretToken("   ") shouldBe null
                    VoiceProtocol.maskSecretToken("a") shouldBe "••••"
                    VoiceProtocol.maskSecretToken("abcd") shouldBe "••••"
                    VoiceProtocol.maskSecretToken("sk-live-secret-1234") shouldBe "••••1234"
                    VoiceProtocol.maskSecretToken("sk-live-secret-1234")!! shouldNotContain "secret"
                }
            }

            When("formatting WebSocket subprotocol") {
                Then("it uses bearer.<permit>") {
                    VoiceProtocol.wsSubprotocol("prm_xyz") shouldBe "bearer.prm_xyz"
                }
            }
        }

        Given("PCM16 amplitude helper") {
            When("computing normalized amplitude for silence and active audio") {
                val silence = ByteArray(320)
                val loud =
                    ByteArray(320).also { buf ->
                        var i = 0
                        while (i + 1 < buf.size) {
                            val sample = 12_000
                            buf[i] = (sample and 0xFF).toByte()
                            buf[i + 1] = ((sample ushr 8) and 0xFF).toByte()
                            i += 2
                        }
                    }

                Then("silence is 0 and active audio stays within (0, 1]") {
                    VoiceRecorder.computeNormalizedAmplitude(silence) shouldBe 0f
                    val active = VoiceRecorder.computeNormalizedAmplitude(loud)
                    active shouldBeGreaterThan 0.5f
                    active shouldBeLessThanOrEqual 1f
                }
            }
        }
    })
