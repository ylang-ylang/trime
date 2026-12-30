/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class VoicePermitCacheTest :
    BehaviorSpec({
        Given("a VoicePermitCache with controllable clock") {
            var nowMs = 1_000_000L
            val cache = VoicePermitCache(clock = { nowMs }, refreshMarginMs = 60_000L)
            val keyA = VoicePermitCache.Key.from("https://magi.cn.csylang.cn", "token-A", enableRefine = true)
            val keyB = VoicePermitCache.Key.from("https://magi.cn.csylang.cn", "token-B", enableRefine = true)
            val keyNoRefine = VoicePermitCache.Key.from("https://magi.cn.csylang.cn", "token-A", enableRefine = false)

            When("caching a reusable 1-hour permit") {
                cache.put(
                    keyA,
                    VoiceProtocol.PermitResponse(
                        permit = "perm-1",
                        ttlMs = 3_600_000L,
                        maxDurationMs = 600_000L,
                        reusable = true,
                    ),
                )

                Then("it hits for the exact key and misses for different token or refine setting") {
                    cache.getValid(keyA)?.permit shouldBe "perm-1"
                    cache.getValid(keyB) shouldBe null
                    cache.getValid(keyNoRefine) shouldBe null
                }

                Then("it refreshes proactively when remaining TTL enters the 60s margin") {
                    nowMs += 3_540_000L
                    cache.getValid(keyA) shouldBe null
                }
            }

            When("attempting to cache a non-reusable HTTP permit") {
                nowMs = 1_000_000L
                val inserted =
                    cache.put(
                        keyA,
                        VoiceProtocol.PermitResponse(
                            permit = "http-once",
                            ttlMs = 60_000L,
                            reusable = false,
                        ),
                    )

                Then("it is ignored") {
                    inserted shouldBe null
                    cache.getValid(keyA) shouldBe null
                }
            }

            When("invalidating conditionally with invalidateIfMatches") {
                nowMs = 1_000_000L
                cache.put(keyA, VoiceProtocol.PermitResponse(permit = "perm-new", ttlMs = 3_600_000L, reusable = true))
                cache.invalidateIfMatches(keyA, "perm-old")

                Then("a newer permit is preserved until invalidated by its own value") {
                    cache.getValid(keyA)?.permit shouldBe "perm-new"
                    cache.invalidateIfMatches(keyA, "perm-new")
                    cache.getValid(keyA) shouldBe null
                }
            }
        }

        Given("VoiceSttClient streaming against MockWebServer") {
            When("running a normal WS dictation session and reusing the cached permit") {
                val server = MockWebServer()
                val permitRequests = AtomicInteger(0)
                val wsProtocols = mutableListOf<String?>()
                val receivedPcm = ByteArrayOutputStream()
                val receivedStartFrames = mutableListOf<String>()

                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> {
                                permitRequests.incrementAndGet()
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """{"permit":"ws_perm_1","jti":"j1","url":"ws://localhost/v1/stream","ttl_ms":3600000,"max_duration_ms":600000,"reusable":true}""",
                                    )
                            }

                            "/v1/stream" -> {
                                val subprotocol = request.getHeader("Sec-WebSocket-Protocol")
                                wsProtocols.add(subprotocol)
                                MockResponse()
                                    .apply {
                                        if (subprotocol != null) {
                                            setHeader("Sec-WebSocket-Protocol", subprotocol)
                                        }
                                    }.withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                val deck = Json.parseToJsonElement(text).jsonObject["deck"]?.jsonPrimitive?.content
                                                if (deck == "start") {
                                                    receivedStartFrames.add(text)
                                                    webSocket.send("""{"deck":"ready","session_id":"sess-1","trace_id":"tr-1"}""")
                                                } else if (deck == "stop") {
                                                    webSocket.send("""{"deck":"text","text":"你好同文","stable_len":4,"refined":true}""")
                                                    webSocket.send("""{"deck":"done"}""")
                                                    webSocket.close(1000, "done")
                                                }
                                            }

                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                bytes: ByteString,
                                            ) {
                                                synchronized(receivedPcm) {
                                                    receivedPcm.write(bytes.toByteArray())
                                                }
                                                webSocket.send("""{"deck":"text","text":"你好","stable_len":1,"refined":false}""")
                                            }
                                        },
                                    )
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }

                server.start()
                try {
                    val baseUrl = server.url("/").toString().trimEnd('/')
                    val client = VoiceSttClient(httpClient = OkHttpClient())
                    val firstChunk = ByteArray(1600) { 1 }
                    val secondChunk = ByteArray(1600) { 2 }
                    val finalRef = AtomicReference<String?>(null)
                    val partials = mutableListOf<Pair<String, Int>>()
                    val doneLatch = CountDownLatch(1)

                    val session =
                        client.startSession(
                            VoiceSttClient.SessionConfig(
                                serverUrl = baseUrl,
                                apiToken = "secret-token-xyz",
                                mode = "tap",
                                enableRefine = true,
                                hotwords = listOf("同文"),
                            ),
                            object : VoiceSttClient.SessionListener {
                                override fun onPartialText(
                                    text: String,
                                    stableLen: Int,
                                    refined: Boolean,
                                ) {
                                    partials.add(text to stableLen)
                                }

                                override fun onFinalText(text: String) {
                                    finalRef.set(text)
                                    doneLatch.countDown()
                                }

                                override fun onError(error: VoiceSttClient.VoiceError) {
                                    doneLatch.countDown()
                                }
                            },
                        )
                    // Send initial chunk before WS ready to verify pre-ready buffering.
                    session.sendAudioChunk(firstChunk)
                    session.sendAudioChunk(secondChunk)
                    session.finishAudio()

                    Then("permit is issued once, subprotocol matches, PCM arrives in order, and final text commits") {
                        doneLatch.await(5, TimeUnit.SECONDS) shouldBe true
                        permitRequests.get() shouldBe 1
                        wsProtocols shouldContain "bearer.ws_perm_1"
                        receivedStartFrames.size shouldBe 1
                        receivedPcm.toByteArray() shouldBe (firstChunk + secondChunk)
                        finalRef.get() shouldBe "你好同文"
                    }

                    // Second session should reuse the cached permit without calling /v1/permits again.
                    val secondLatch = CountDownLatch(1)
                    val secondFinal = AtomicReference<String?>(null)
                    val session2 =
                        client.startSession(
                            VoiceSttClient.SessionConfig(
                                serverUrl = baseUrl,
                                apiToken = "secret-token-xyz",
                                mode = "tap",
                                enableRefine = true,
                            ),
                            object : VoiceSttClient.SessionListener {
                                override fun onFinalText(text: String) {
                                    secondFinal.set(text)
                                    secondLatch.countDown()
                                }

                                override fun onError(error: VoiceSttClient.VoiceError) {
                                    secondLatch.countDown()
                                }
                            },
                        )
                    session2.sendAudioChunk(firstChunk)
                    session2.finishAudio()

                    Then("second session reuses cached permit") {
                        secondLatch.await(5, TimeUnit.SECONDS) shouldBe true
                        permitRequests.get() shouldBe 1
                        secondFinal.get() shouldBe "你好同文"
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("a cached permit is rejected with invalid_permit / 4003") {
                val server = MockWebServer()
                val permitRequests = AtomicInteger(0)
                val replayedPcm = ByteArrayOutputStream()
                val seenSubprotocols = mutableListOf<String?>()

                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> {
                                permitRequests.incrementAndGet()
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """{"permit":"fresh_perm_2","jti":"j2","url":"ws://localhost/v1/stream","ttl_ms":3600000,"max_duration_ms":600000,"reusable":true}""",
                                    )
                            }

                            "/v1/stream" -> {
                                val subprotocol = request.getHeader("Sec-WebSocket-Protocol")
                                seenSubprotocols.add(subprotocol)
                                if (subprotocol == "bearer.stale_perm_0") {
                                    MockResponse()
                                        .setHeader("Sec-WebSocket-Protocol", subprotocol)
                                        .withWebSocketUpgrade(
                                            object : WebSocketListener() {
                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    text: String,
                                                ) {
                                                    webSocket.send("""{"deck":"error","code":"invalid_permit","message":"expired"}""")
                                                    webSocket.close(4003, "invalid_permit")
                                                }
                                            },
                                        )
                                } else {
                                    MockResponse()
                                        .apply {
                                            if (subprotocol != null) {
                                                setHeader("Sec-WebSocket-Protocol", subprotocol)
                                            }
                                        }.withWebSocketUpgrade(
                                            object : WebSocketListener() {
                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    text: String,
                                                ) {
                                                    val deck = Json.parseToJsonElement(text).jsonObject["deck"]?.jsonPrimitive?.content
                                                    if (deck == "start") {
                                                        webSocket.send("""{"deck":"ready","session_id":"sess-2","trace_id":"tr-2"}""")
                                                    } else if (deck == "stop") {
                                                        webSocket.send("""{"deck":"text","text":"重连成功","stable_len":4,"refined":true}""")
                                                        webSocket.send("""{"deck":"done"}""")
                                                        webSocket.close(1000, "done")
                                                    }
                                                }

                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    bytes: ByteString,
                                                ) {
                                                    synchronized(replayedPcm) {
                                                        replayedPcm.write(bytes.toByteArray())
                                                    }
                                                }
                                            },
                                        )
                                }
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }

                server.start()
                try {
                    val baseUrl = server.url("/").toString().trimEnd('/')
                    val cache = VoicePermitCache()
                    val key = VoicePermitCache.Key.from(baseUrl, "secret-token-xyz", enableRefine = true)
                    cache.put(
                        key,
                        VoiceProtocol.PermitResponse(
                            permit = "stale_perm_0",
                            ttlMs = 3_600_000L,
                            reusable = true,
                        ),
                    )
                    val client = VoiceSttClient(httpClient = OkHttpClient(), permitCache = cache)
                    val audio = ByteArray(2400) { (it % 127).toByte() }
                    val latch = CountDownLatch(1)
                    val resultRef = AtomicReference<String?>(null)

                    val session =
                        client.startSession(
                            VoiceSttClient.SessionConfig(
                                serverUrl = baseUrl,
                                apiToken = "secret-token-xyz",
                                mode = "tap",
                                enableRefine = true,
                            ),
                            object : VoiceSttClient.SessionListener {
                                override fun onFinalText(text: String) {
                                    resultRef.set(text)
                                    latch.countDown()
                                }

                                override fun onError(error: VoiceSttClient.VoiceError) {
                                    latch.countDown()
                                }
                            },
                        )
                    session.sendAudioChunk(audio)
                    session.finishAudio()

                    Then("it clears cache, re-issues permit, replays PCM, and delivers final text") {
                        latch.await(5, TimeUnit.SECONDS) shouldBe true
                        permitRequests.get() shouldBe 1
                        seenSubprotocols shouldBe listOf("bearer.stale_perm_0", "bearer.fresh_perm_2")
                        replayedPcm.toByteArray() shouldBe audio
                        resultRef.get() shouldBe "重连成功"
                        cache.getValid(key)?.permit shouldBe "fresh_perm_2"
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("a cached permit is rejected with permit_expired / 4001") {
                val server = MockWebServer()
                val permitRequests = AtomicInteger(0)
                val replayedPcm = ByteArrayOutputStream()
                val seenSubprotocols = mutableListOf<String?>()

                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> {
                                permitRequests.incrementAndGet()
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """{"permit":"fresh_perm_4001","jti":"j3","url":"ws://localhost/v1/stream","ttl_ms":3600000,"max_duration_ms":600000,"reusable":true}""",
                                    )
                            }

                            "/v1/stream" -> {
                                val subprotocol = request.getHeader("Sec-WebSocket-Protocol")
                                seenSubprotocols.add(subprotocol)
                                if (subprotocol == "bearer.expired_perm_4001") {
                                    MockResponse()
                                        .setHeader("Sec-WebSocket-Protocol", subprotocol)
                                        .withWebSocketUpgrade(
                                            object : WebSocketListener() {
                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    text: String,
                                                ) {
                                                    webSocket.send("""{"deck":"error","code":"permit_expired","message":"permit expired"}""")
                                                    webSocket.close(4001, "permit_expired")
                                                }
                                            },
                                        )
                                } else {
                                    MockResponse()
                                        .apply {
                                            if (subprotocol != null) {
                                                setHeader("Sec-WebSocket-Protocol", subprotocol)
                                            }
                                        }.withWebSocketUpgrade(
                                            object : WebSocketListener() {
                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    text: String,
                                                ) {
                                                    val deck = Json.parseToJsonElement(text).jsonObject["deck"]?.jsonPrimitive?.content
                                                    if (deck == "start") {
                                                        webSocket.send("""{"deck":"ready","session_id":"sess-3","trace_id":"tr-3"}""")
                                                    } else if (deck == "stop") {
                                                        webSocket.send("""{"deck":"text","text":"过期自愈成功","stable_len":6,"refined":true}""")
                                                        webSocket.send("""{"deck":"done"}""")
                                                        webSocket.close(1000, "done")
                                                    }
                                                }

                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    bytes: ByteString,
                                                ) {
                                                    synchronized(replayedPcm) {
                                                        replayedPcm.write(bytes.toByteArray())
                                                    }
                                                }
                                            },
                                        )
                                }
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }

                server.start()
                try {
                    val baseUrl = server.url("/").toString().trimEnd('/')
                    val cache = VoicePermitCache()
                    val key = VoicePermitCache.Key.from(baseUrl, "secret-token-xyz", enableRefine = true)
                    cache.put(
                        key,
                        VoiceProtocol.PermitResponse(
                            permit = "expired_perm_4001",
                            ttlMs = 3_600_000L,
                            reusable = true,
                        ),
                    )
                    val client = VoiceSttClient(httpClient = OkHttpClient(), permitCache = cache)
                    val audio = ByteArray(2400) { ((it + 7) % 127).toByte() }
                    val latch = CountDownLatch(1)
                    val resultRef = AtomicReference<String?>(null)

                    val session =
                        client.startSession(
                            VoiceSttClient.SessionConfig(
                                serverUrl = baseUrl,
                                apiToken = "secret-token-xyz",
                                mode = "tap",
                                enableRefine = true,
                            ),
                            object : VoiceSttClient.SessionListener {
                                override fun onFinalText(text: String) {
                                    resultRef.set(text)
                                    latch.countDown()
                                }

                                override fun onError(error: VoiceSttClient.VoiceError) {
                                    latch.countDown()
                                }
                            },
                        )
                    session.sendAudioChunk(audio)
                    session.finishAudio()

                    Then("it clears cache, re-issues permit on 4001/permit_expired, replays PCM, and delivers final text") {
                        latch.await(5, TimeUnit.SECONDS) shouldBe true
                        permitRequests.get() shouldBe 1
                        seenSubprotocols shouldBe listOf("bearer.expired_perm_4001", "bearer.fresh_perm_4001")
                        replayedPcm.toByteArray() shouldBe audio
                        resultRef.get() shouldBe "过期自愈成功"
                        cache.getValid(key)?.permit shouldBe "fresh_perm_4001"
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("WS drops unexpectedly before done") {
                val server = MockWebServer()
                val dictateAuthHeader = AtomicReference<String?>(null)
                val dictateContentType = AtomicReference<String?>(null)
                val dictateSampleRate = AtomicReference<String?>(null)
                val dictateBody = AtomicReference<ByteArray?>(null)

                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/v1/permits" -> {
                                val reqBody = request.body.readUtf8()
                                val mode = Json.parseToJsonElement(reqBody).jsonObject["mode"]?.jsonPrimitive?.content
                                if (mode == "ws") {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody("""{"permit":"ws_drop_perm","ttl_ms":3600000,"reusable":true}""")
                                } else {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody("""{"permit":"http_fallback_perm","ttl_ms":60000,"reusable":false}""")
                                }
                            }

                            "/v1/stream" -> {
                                // Simulate proxy rejecting/breaking WS upgrade with 502.
                                MockResponse().setResponseCode(502).setBody("Bad Gateway")
                            }

                            "/v1/dictate" -> {
                                dictateAuthHeader.set(request.getHeader("Authorization"))
                                dictateContentType.set(request.getHeader("Content-Type"))
                                dictateSampleRate.set(request.getHeader("X-Audio-Sample-Rate"))
                                dictateBody.set(request.body.readByteArray())
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody("""{"text":"兜底识别成功","raw_text":"兜底识别成功","duration_ms":100,"refined":true,"session_id":"http-1"}""")
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }

                server.start()
                try {
                    val baseUrl = server.url("/").toString().trimEnd('/')
                    val client = VoiceSttClient(httpClient = OkHttpClient())
                    val audio = ByteArray(3200) { 42 }
                    val latch = CountDownLatch(1)
                    val resultRef = AtomicReference<String?>(null)

                    val session =
                        client.startSession(
                            VoiceSttClient.SessionConfig(
                                serverUrl = baseUrl,
                                apiToken = "secret-token-xyz",
                                mode = "tap",
                                enableRefine = true,
                            ),
                            object : VoiceSttClient.SessionListener {
                                override fun onFinalText(text: String) {
                                    resultRef.set(text)
                                    latch.countDown()
                                }

                                override fun onError(error: VoiceSttClient.VoiceError) {
                                    latch.countDown()
                                }
                            },
                        )
                    session.sendAudioChunk(audio)
                    session.finishAudio()

                    Then("it automatically falls back to POST /v1/dictate with HTTP permit and raw PCM") {
                        latch.await(5, TimeUnit.SECONDS) shouldBe true
                        resultRef.get() shouldBe "兜底识别成功"
                        dictateAuthHeader.get() shouldBe "Bearer http_fallback_perm"
                        dictateContentType.get() shouldBe "audio/pcm"
                        dictateSampleRate.get() shouldBe "16000"
                        dictateBody.get() shouldBe audio
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("running testConnection for health + valid and invalid tokens") {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/health" ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody("""{"ok":true,"codecs":["pcm16","opus"]}""")

                            "/v1/permits" -> {
                                if (request.getHeader("Authorization") == "Bearer good-token") {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody("""{"permit":"ok_perm","ttl_ms":3600000,"reusable":true}""")
                                } else {
                                    MockResponse()
                                        .setResponseCode(401)
                                        .setBody("""{"error":"unauthorized","message":"invalid token"}""")
                                }
                            }

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val baseUrl = server.url("/").toString().trimEnd('/')
                    val client = VoiceSttClient(httpClient = OkHttpClient())

                    val okResult = runBlocking { client.testConnection(baseUrl, "good-token", true) }
                    val badResult = runBlocking { client.testConnection(baseUrl, "bad-token", true) }
                    val noTokenResult = runBlocking { client.testConnection(baseUrl, "", true) }

                    Then("results accurately reflect health and auth status") {
                        okResult.healthOk shouldBe true
                        okResult.codecs shouldBe listOf("pcm16", "opus")
                        okResult.tokenChecked shouldBe true
                        okResult.authOk shouldBe true

                        badResult.healthOk shouldBe true
                        badResult.tokenChecked shouldBe true
                        badResult.authOk shouldBe false
                        badResult.authHttpCode shouldBe 401
                        badResult.authError shouldNotBe null

                        noTokenResult.healthOk shouldBe true
                        noTokenResult.tokenChecked shouldBe false
                    }
                } finally {
                    server.shutdown()
                }
            }

            When("running testConnection against Magi /health JSON and /v1/permits") {
                val server = MockWebServer()
                val healthMode = AtomicReference("ok")
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                            "/health" ->
                                if (healthMode.get() == "ok") {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody(
                                            """{"status":"ok","backends":{"vm202-stt":{"status":"up","state":"active","latency_ms":4.53}}}""",
                                        )
                                } else {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setBody("""{"status":"degraded"}""")
                                }

                            "/v1/permits" ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody("""{"permit":"magi_perm","ttl_ms":3600000,"reusable":true}""")

                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                server.start()
                try {
                    val baseUrl = server.url("/").toString().trimEnd('/')
                    val client = VoiceSttClient(httpClient = OkHttpClient())

                    val okResult = runBlocking { client.testConnection(baseUrl, "magi-token", true) }
                    healthMode.set("degraded")
                    val degradedResult = runBlocking { client.testConnection(baseUrl, "magi-token", true) }

                    Then("Magi status=ok passes health+auth with empty codecs and status=degraded fails") {
                        okResult.healthOk shouldBe true
                        okResult.codecs shouldBe emptyList()
                        okResult.tokenChecked shouldBe true
                        okResult.authOk shouldBe true

                        degradedResult.healthOk shouldBe false
                        degradedResult.tokenChecked shouldBe false
                        degradedResult.healthError shouldBe "Server reported status=degraded"
                    }
                } finally {
                    server.shutdown()
                }
            }
        }
    })
