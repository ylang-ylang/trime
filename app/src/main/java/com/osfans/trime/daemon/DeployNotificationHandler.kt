/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.daemon

import com.osfans.trime.core.RimeMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Losslessly buffers and sequentially processes [RimeMessage.DeployMessage] transitions so that
 * deploy notifications cannot be dropped by a bounded SharedFlow or permanently killed by logcat
 * or notification errors.
 */
internal class DeployNotificationHandler(
    private val showProgress: suspend () -> Unit,
    private val showSuccess: suspend () -> Unit,
    private val showFailure: suspend (trace: String) -> Unit,
    private val clearLogcat: suspend () -> Unit,
    private val readFailureLog: suspend () -> String,
    private val onWarning: (message: String, cause: Throwable) -> Unit = { _, _ -> },
    private val maxFailureLogChars: Int = MAX_DEPLOY_LOG_CHARS,
) {
    private val channel = Channel<RimeMessage.DeployMessage>(Channel.UNLIMITED)

    fun enqueue(message: RimeMessage.DeployMessage) {
        channel.trySend(message)
    }

    fun start(scope: CoroutineScope): Job = scope.launch {
        for (message in channel) {
            handleStateSafely(message.data)
        }
    }

    fun close() {
        channel.close()
    }

    suspend fun handleStateSafely(state: RimeMessage.DeployMessage.State) {
        try {
            handleState(state)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            onWarning("Failed to handle deploy notification state=$state", t)
        }
    }

    private suspend fun handleState(state: RimeMessage.DeployMessage.State) {
        when (state) {
            RimeMessage.DeployMessage.State.Start -> {
                showProgress()
                try {
                    clearLogcat()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    onWarning("Failed to clear logcat on deploy start", t)
                }
            }

            RimeMessage.DeployMessage.State.Success -> {
                showSuccess()
            }

            RimeMessage.DeployMessage.State.Failure -> {
                val rawLog =
                    try {
                        readFailureLog()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        onWarning("Failed to read deploy failure logcat", t)
                        ""
                    }
                showFailure(truncateDeployLog(rawLog, maxFailureLogChars))
            }
        }
    }

    companion object {
        const val MAX_DEPLOY_LOG_CHARS = 64 * 1024
        const val TRUNCATED_MARKER = "<truncated>\n"

        fun truncateDeployLog(
            log: String,
            maxChars: Int = MAX_DEPLOY_LOG_CHARS,
        ): String {
            if (log.length <= maxChars) return log
            if (maxChars <= TRUNCATED_MARKER.length) {
                return TRUNCATED_MARKER.take(maxChars)
            }
            val tailBudget = maxChars - TRUNCATED_MARKER.length
            return TRUNCATED_MARKER + log.takeLast(tailBudget)
        }
    }
}
