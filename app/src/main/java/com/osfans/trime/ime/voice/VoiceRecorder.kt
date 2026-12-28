/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Captures 16 kHz mono 16-bit little-endian signed PCM audio in ~100 ms chunks (3200 bytes),
 * reporting normalized amplitude (`0f..1f`) for visual feedback.
 */
class VoiceRecorder {
    private class ActiveRecording(
        val audioRecord: AudioRecord,
        private val released: AtomicBoolean = AtomicBoolean(false),
    ) {
        fun releaseOnce() {
            if (!released.compareAndSet(false, true)) return
            runCatching {
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
            }
            runCatching { audioRecord.release() }
        }
    }

    private val recording = AtomicBoolean(false)
    private var recordThread: Thread? = null

    @Volatile
    private var activeRecording: ActiveRecording? = null

    val isRecording: Boolean
        get() = recording.get()

    /**
     * Starts recording immediately. Caller must verify `RECORD_AUDIO` permission beforehand.
     *
     * @return `Result.success(Unit)` if recording started, or `Result.failure(Throwable)` if
     *   permission was revoked or audio hardware could not be initialized.
     */
    @SuppressLint("MissingPermission")
    fun start(
        onChunk: (ByteArray) -> Unit,
        onAmplitude: (Float) -> Unit,
        onError: (Throwable) -> Unit,
    ): Result<Unit> {
        if (!recording.compareAndSet(false, true)) {
            return Result.success(Unit)
        }

        val minBufSize =
            AudioRecord.getMinBufferSize(
                VoiceProtocol.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        if (minBufSize <= 0) {
            recording.set(false)
            return Result.failure(IllegalStateException("AudioRecord.getMinBufferSize failed: $minBufSize"))
        }

        val bufferSize = maxOf(minBufSize * 2, VoiceProtocol.CHUNK_BYTES * 4)
        val recorder =
            createAudioRecord(bufferSize).getOrElse { error ->
                recording.set(false)
                return Result.failure(error)
            }

        val active = ActiveRecording(recorder)
        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                active.releaseOnce()
                recording.set(false)
                return Result.failure(IllegalStateException("AudioRecord failed to enter recording state"))
            }
        } catch (t: Throwable) {
            active.releaseOnce()
            recording.set(false)
            return Result.failure(t)
        }

        activeRecording = active
        val thread =
            Thread(
                {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    val chunkBuffer = ByteArray(VoiceProtocol.CHUNK_BYTES)
                    var filled = 0
                    try {
                        while (recording.get()) {
                            val read =
                                recorder.read(
                                    chunkBuffer,
                                    filled,
                                    chunkBuffer.size - filled,
                                )
                            when {
                                read > 0 -> {
                                    filled += read
                                    if (filled >= chunkBuffer.size) {
                                        val chunk = chunkBuffer.copyOf(filled)
                                        onAmplitude(computeNormalizedAmplitude(chunk, filled))
                                        onChunk(chunk)
                                        filled = 0
                                    }
                                }

                                read == 0 -> continue

                                else -> {
                                    if (recording.get()) {
                                        Timber.w("AudioRecord.read returned error code %d", read)
                                        onError(IllegalStateException("AudioRecord read error: $read"))
                                    }
                                    break
                                }
                            }
                        }
                        // Flush any trailing partial PCM frame (aligned to 2-byte PCM16 samples).
                        val alignedTail = filled and 1.inv()
                        if (alignedTail > 0) {
                            val tail = chunkBuffer.copyOf(alignedTail)
                            onAmplitude(computeNormalizedAmplitude(tail, alignedTail))
                            onChunk(tail)
                        }
                    } catch (t: Throwable) {
                        if (recording.get()) {
                            Timber.e(t, "Unexpected error in VoiceRecorder loop")
                            onError(t)
                        }
                    } finally {
                        recording.set(false)
                        active.releaseOnce()
                        if (activeRecording === active) {
                            activeRecording = null
                        }
                    }
                },
                "TrimeVoiceRecorder",
            )
        recordThread = thread
        thread.start()
        return Result.success(Unit)
    }

    /**
     * Stops recording, flushes any remaining tail bytes, and releases the [AudioRecord].
     * Safe to call multiple times from any thread.
     */
    fun stopAndRelease() {
        val wasRecording = recording.getAndSet(false)
        val active = activeRecording
        if (wasRecording && active != null) {
            runCatching {
                if (active.audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    active.audioRecord.stop()
                }
            }
        }
        val thread = recordThread
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(500L) }
        }
        if (thread == null || !thread.isAlive) {
            recordThread = null
            if (active != null) {
                active.releaseOnce()
                if (activeRecording === active) {
                    activeRecording = null
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSize: Int): Result<AudioRecord> {
        val sources =
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
        var lastError: Throwable? = null
        for (source in sources) {
            try {
                val candidate =
                    AudioRecord(
                        source,
                        VoiceProtocol.SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize,
                    )
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return Result.success(candidate)
                }
                candidate.release()
                lastError = IllegalStateException("AudioRecord not initialized for source=$source")
            } catch (t: Throwable) {
                lastError = t
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Unable to initialize AudioRecord"))
    }

    companion object {
        /**
         * Computes a smooth normalized amplitude in `[0f, 1f]` from signed 16-bit LE PCM bytes.
         */
        fun computeNormalizedAmplitude(
            pcmBytes: ByteArray,
            length: Int = pcmBytes.size,
        ): Float {
            val sampleCount = length / 2
            if (sampleCount <= 0) return 0f
            var sumSq = 0.0
            var i = 0
            while (i + 1 < length) {
                val low = pcmBytes[i].toInt() and 0xFF
                val high = pcmBytes[i + 1].toInt()
                val sample = (high shl 8) or low
                sumSq += sample.toDouble() * sample.toDouble()
                i += 2
            }
            val rms = sqrt(sumSq / sampleCount) / 32768.0
            // Boost typical speech RMS (~0.02..0.25) into a responsive 0..1 visual range.
            val boosted = sqrt(min(1.0, rms * 5.0))
            return boosted.toFloat().coerceIn(0f, 1f)
        }
    }
}
