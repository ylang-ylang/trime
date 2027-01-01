/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.daemon

import com.osfans.trime.core.RimeMessage
import com.osfans.trime.core.RimeMessage.DeployMessage
import com.osfans.trime.core.RimeMessage.DeployMessage.State
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import java.io.IOException

class DeployNotificationHandlerTest :
    BehaviorSpec({
        Given("DeployNotificationHandler") {
            When("Start then Success arrives and logcat --clear throws") {
                Then("it records a warning and still transitions cleanly to Success") {
                    runBlocking {
                        val events = mutableListOf<String>()
                        val warnings = mutableListOf<Pair<String, Throwable>>()
                        val handler =
                            DeployNotificationHandler(
                                showProgress = { events += "progress" },
                                showSuccess = { events += "success" },
                                showFailure = { events += "failure:$it" },
                                clearLogcat = { throw IOException("logcat --clear denied") },
                                readFailureLog = { "" },
                                onWarning = { msg, err -> warnings += msg to err },
                            )

                        val job = handler.start(this)
                        handler.enqueue(DeployMessage(State.Start))
                        handler.enqueue(DeployMessage(State.Success))
                        handler.close()
                        job.join()

                        events shouldBe listOf("progress", "success")
                        warnings shouldHaveSize 1
                        warnings.single().second.message shouldBe "logcat --clear denied"
                    }
                }
            }

            When("Start then Failure arrives and reading logcat throws") {
                Then("it still shows Failure with an empty fallback trace instead of leaving progress stuck") {
                    runBlocking {
                        val events = mutableListOf<String>()
                        val warnings = mutableListOf<Pair<String, Throwable>>()
                        val handler =
                            DeployNotificationHandler(
                                showProgress = { events += "progress" },
                                showSuccess = { events += "success" },
                                showFailure = { trace -> events += "failure:$trace" },
                                clearLogcat = {},
                                readFailureLog = { throw IOException("logcat unavailable") },
                                onWarning = { msg, err -> warnings += msg to err },
                            )

                        val job = handler.start(this)
                        handler.enqueue(DeployMessage(State.Start))
                        handler.enqueue(DeployMessage(State.Failure))
                        handler.close()
                        job.join()

                        events shouldBe listOf("progress", "failure:")
                        warnings shouldHaveSize 1
                        warnings.single().second.message shouldBe "logcat unavailable"
                    }
                }
            }

            When("the deploy failure log exceeds the safe Binder char budget") {
                Then("it truncates to the budget, marks truncation, and preserves the latest tail error") {
                    runBlocking {
                        val capturedTraces = mutableListOf<String>()
                        val maxChars = 1024
                        val oldNoise = "W/rime.trime: old warning line\n".repeat(100)
                        val finalError = "E/rime.trime: fatal schema syntax error at line 42"
                        val oversizedLog = oldNoise + finalError

                        val handler =
                            DeployNotificationHandler(
                                showProgress = {},
                                showSuccess = {},
                                showFailure = { capturedTraces += it },
                                clearLogcat = {},
                                readFailureLog = { oversizedLog },
                                maxFailureLogChars = maxChars,
                            )

                        val job = handler.start(this)
                        handler.enqueue(DeployMessage(State.Failure))
                        handler.close()
                        job.join()

                        capturedTraces shouldHaveSize 1
                        val trace = capturedTraces.single()
                        trace.length shouldBe maxChars
                        trace shouldStartWith DeployNotificationHandler.TRUNCATED_MARKER
                        trace shouldEndWith finalError
                    }
                }

                Then("truncateDeployLog leaves logs within budget unchanged and handles tiny limits") {
                    val shortLog = "W/rime.trime: minor warning"
                    DeployNotificationHandler.truncateDeployLog(shortLog, maxChars = 1024) shouldBe shortLog
                    DeployNotificationHandler.truncateDeployLog("a".repeat(100), maxChars = 5).length shouldBe 5

                    val defaultBudgetLog =
                        "x".repeat(DeployNotificationHandler.MAX_DEPLOY_LOG_CHARS + 500) + "TAIL_ERROR"
                    val truncatedDefault = DeployNotificationHandler.truncateDeployLog(defaultBudgetLog)
                    truncatedDefault.length shouldBe DeployNotificationHandler.MAX_DEPLOY_LOG_CHARS
                    truncatedDefault shouldStartWith DeployNotificationHandler.TRUNCATED_MARKER
                    truncatedDefault shouldContain "TAIL_ERROR"
                }
            }

            When("a rapid burst of transitions arrives and one notification callback throws") {
                Then("no events are dropped and subsequent transitions still complete in FIFO order") {
                    runBlocking {
                        val observed = mutableListOf<String>()
                        val warnings = mutableListOf<Pair<String, Throwable>>()
                        var failureAttempt = 0
                        val handler =
                            DeployNotificationHandler(
                                showProgress = { observed += "start" },
                                showSuccess = { observed += "success" },
                                showFailure = { trace ->
                                    failureAttempt++
                                    if (failureAttempt == 1) {
                                        throw RuntimeException("TransactionTooLargeException")
                                    }
                                    observed += "failure:$trace"
                                },
                                clearLogcat = {},
                                readFailureLog = { "err#$failureAttempt" },
                                onWarning = { msg, err -> warnings += msg to err },
                            )

                        // Buffer 40 messages (> SharedFlow's old extraBufferCapacity = 15) before consumer starts.
                        val burst =
                            buildList<RimeMessage.DeployMessage> {
                                add(DeployMessage(State.Start))
                                add(DeployMessage(State.Failure)) // throws on first failure attempt
                                repeat(18) {
                                    add(DeployMessage(State.Start))
                                    add(DeployMessage(State.Success))
                                }
                                add(DeployMessage(State.Start))
                                add(DeployMessage(State.Failure)) // succeeds on second failure attempt
                            }
                        burst.forEach(handler::enqueue)

                        val job = handler.start(this)
                        handler.close()
                        job.join()

                        warnings shouldHaveSize 1
                        warnings.single().second.message shouldBe "TransactionTooLargeException"

                        val expected =
                            buildList {
                                add("start")
                                repeat(18) {
                                    add("start")
                                    add("success")
                                }
                                add("start")
                                add("failure:err#1")
                            }
                        observed shouldBe expected
                    }
                }
            }
        }
    })
