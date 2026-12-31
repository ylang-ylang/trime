/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for VoiceSttClient terminal text invariants:
 * - Clean server `text("")` + `done` and HTTP 200 `/v1/dictate` `{"text":""}` MUST honor the
 *   server's authoritative empty result (respecting server noise gates and voiceprint filtering).
 * - Abnormal transport / HTTP fallback failures (WS drop with HTTP 503 / permit error / empty PCM)
 *   salvage the last non-empty streamed preview instead of wiping user speech with an error.
 */
class VoiceSttClientFallbackTest :
    BehaviorSpec({
        fun newClient(): VoiceSttClient = VoiceSttClient(
            httpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .build(),
            permitCache = VoicePermitCache(),
            finalResultTimeoutMs = 5_000L,
        )

        fun permitResponse(mode: String): MockResponse = if (mode == "http") {
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"permit":"http_perm_1","jti":"h1","url":"http://localhost/v1/dictate","ttl_ms":60000,"max_duration_ms":600000,"reusable":false}""")
        } else {
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"permit":"ws_perm_1","jti":"w1","url":"ws://localhost/v1/stream","ttl_ms":3600000,"max_duration_ms":600000,"reusable":true}""")
        }

        fun runSession(
            server: MockWebServer,
            sendChunkBeforeStop: Boolean = true,
        ): Triple<List<String>, String?, VoiceSttClient.VoiceError?> {
            val client = newClient()
            val partials = Collections.synchronizedList(mutableListOf<String>())
            val finalRef = AtomicReference<String?>(null)
            val errorRef = AtomicReference<VoiceSttClient.VoiceError?>(null)
            val readyLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(1)

            val session =
                client.startSession(
                    VoiceSttClient.SessionConfig(
                        serverUrl = server.url("/").toString(),
                        apiToken = "test-secret-token",
                        mode = "hold",
                        enableRefine = true,
                    ),
                    object : VoiceSttClient.SessionListener {
                        override fun onReady() {
                            readyLatch.countDown()
                        }

                        override fun onPartialText(
                            text: String,
                            stableLen: Int,
                            refined: Boolean,
                        ) {
                            partials.add(text)
                        }

                        override fun onFinalText(text: String) {
                            finalRef.set(text)
                            doneLatch.countDown()
                        }

                        override fun onError(error: VoiceSttClient.VoiceError) {
                            errorRef.set(error)
                            doneLatch.countDown()
                        }
                    },
                )

            readyLatch.await(5, TimeUnit.SECONDS) shouldBe true
            if (sendChunkBeforeStop) {
                session.sendAudioChunk(ByteArray(VoiceProtocol.CHUNK_BYTES) { 1 })
            }
            session.finishAudio()
            doneLatch.await(5, TimeUnit.SECONDS) shouldBe true
            return Triple(partials.toList(), finalRef.get(), errorRef.get())
        }

        Given("VoiceSttClient authoritative server rejection vs abnormal transport failure salvage") {
            When("server emits text('你好') then authoritative blank text('') on stop then done") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> permitResponse("ws")

                            "/v1/stream" -> {
                                val sub = request.getHeader("Sec-WebSocket-Protocol")
                                MockResponse()
                                    .apply { if (sub != null) setHeader("Sec-WebSocket-Protocol", sub) }
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                if (text.contains("\"start\"")) {
                                                    webSocket.send("""{"deck":"ready","session_id":"s1","trace_id":"t1"}""")
                                                    webSocket.send("""{"deck":"text","text":"你好","stable_len":0,"refined":false}""")
                                                } else if (text.contains("\"stop\"")) {
                                                    webSocket.send("""{"deck":"text","text":"","stable_len":0,"refined":true}""")
                                                    webSocket.send("""{"deck":"done"}""")
                                                    webSocket.close(1000, "done")
                                                }
                                            }
                                        },
                                    )
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val (partials, finalText, error) = runSession(server)

                    Then("client honors the clean server rejection (noise gate / voiceprint filter)") {
                        error shouldBe null
                        partials shouldBe listOf("你好", "")
                        finalText shouldBe ""
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("server emits text('你好') then refined text('你好，世界', refined=true) then done") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> permitResponse("ws")

                            "/v1/stream" -> {
                                val sub = request.getHeader("Sec-WebSocket-Protocol")
                                MockResponse()
                                    .apply { if (sub != null) setHeader("Sec-WebSocket-Protocol", sub) }
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                if (text.contains("\"start\"")) {
                                                    webSocket.send("""{"deck":"ready","session_id":"s2","trace_id":"t2"}""")
                                                    webSocket.send("""{"deck":"text","text":"你好","stable_len":0,"refined":false}""")
                                                } else if (text.contains("\"stop\"")) {
                                                    webSocket.send("""{"deck":"text","text":"你好，世界","stable_len":5,"refined":true}""")
                                                    webSocket.send("""{"deck":"done"}""")
                                                    webSocket.close(1000, "done")
                                                }
                                            }
                                        },
                                    )
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val (partials, finalText, error) = runSession(server)

                    Then("legitimate non-empty refined text replaces the earlier preview") {
                        error shouldBe null
                        partials shouldBe listOf("你好", "你好，世界")
                        finalText shouldBe "你好，世界"
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("server emits text('你好'), WS drops on stop, and HTTP /v1/dictate cleanly returns 200 empty text") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> {
                                val body = request.body.readUtf8()
                                permitResponse(if (body.contains("\"http\"")) "http" else "ws")
                            }

                            "/v1/stream" -> {
                                val sub = request.getHeader("Sec-WebSocket-Protocol")
                                MockResponse()
                                    .apply { if (sub != null) setHeader("Sec-WebSocket-Protocol", sub) }
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                if (text.contains("\"start\"")) {
                                                    webSocket.send("""{"deck":"ready","session_id":"s3","trace_id":"t3"}""")
                                                    webSocket.send("""{"deck":"text","text":"你好","stable_len":0,"refined":false}""")
                                                } else if (text.contains("\"stop\"")) {
                                                    webSocket.close(1011, "drop")
                                                }
                                            }
                                        },
                                    )
                            }

                            "/v1/dictate" ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody("""{"text":"","raw_text":"","duration_ms":300,"refined":false,"session_id":"h3"}""")

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val (_, finalText, error) = runSession(server)

                    Then("client honors the authoritative HTTP 200 empty result") {
                        error shouldBe null
                        finalText shouldBe ""
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("server emits text('你好'), WS drops on stop, and HTTP /v1/dictate fails with HTTP 503") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> {
                                val body = request.body.readUtf8()
                                permitResponse(if (body.contains("\"http\"")) "http" else "ws")
                            }

                            "/v1/stream" -> {
                                val sub = request.getHeader("Sec-WebSocket-Protocol")
                                MockResponse()
                                    .apply { if (sub != null) setHeader("Sec-WebSocket-Protocol", sub) }
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                if (text.contains("\"start\"")) {
                                                    webSocket.send("""{"deck":"ready","session_id":"s4","trace_id":"t4"}""")
                                                    webSocket.send("""{"deck":"text","text":"你好","stable_len":0,"refined":false}""")
                                                } else if (text.contains("\"stop\"")) {
                                                    webSocket.close(1011, "drop")
                                                }
                                            }
                                        },
                                    )
                            }

                            "/v1/dictate" -> MockResponse().setResponseCode(503).setBody("""{"error":"unavailable"}""")

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val (_, finalText, error) = runSession(server)

                    Then("abnormal HTTP failure salvages '你好' via onFinalText instead of failing and wiping text") {
                        error shouldBe null
                        finalText shouldBe "你好"
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("server emits text('你好') and WS drops abnormally on stop with empty PCM snapshot") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> permitResponse("ws")

                            "/v1/stream" -> {
                                val sub = request.getHeader("Sec-WebSocket-Protocol")
                                MockResponse()
                                    .apply { if (sub != null) setHeader("Sec-WebSocket-Protocol", sub) }
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                if (text.contains("\"start\"")) {
                                                    webSocket.send("""{"deck":"ready","session_id":"s5","trace_id":"t5"}""")
                                                    webSocket.send("""{"deck":"text","text":"你好","stable_len":0,"refined":false}""")
                                                } else if (text.contains("\"stop\"")) {
                                                    webSocket.close(1011, "drop")
                                                }
                                            }
                                        },
                                    )
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val (_, finalText, error) = runSession(server, sendChunkBeforeStop = false)

                    Then("abnormal drop with no audio buffer salvages '你好'") {
                        error shouldBe null
                        finalText shouldBe "你好"
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("session is completely silent and server emits done without any text") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> permitResponse("ws")

                            "/v1/stream" -> {
                                val sub = request.getHeader("Sec-WebSocket-Protocol")
                                MockResponse()
                                    .apply { if (sub != null) setHeader("Sec-WebSocket-Protocol", sub) }
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                if (text.contains("\"start\"")) {
                                                    webSocket.send("""{"deck":"ready","session_id":"s6","trace_id":"t6"}""")
                                                } else if (text.contains("\"stop\"")) {
                                                    webSocket.send("""{"deck":"done"}""")
                                                    webSocket.close(1000, "done")
                                                }
                                            }
                                        },
                                    )
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val (_, finalText, error) = runSession(server)

                    Then("onFinalText returns empty string as expected") {
                        error shouldBe null
                        finalText shouldBe ""
                    }
                } finally {
                    server.shutdown()
                }
            }
        }
    })
