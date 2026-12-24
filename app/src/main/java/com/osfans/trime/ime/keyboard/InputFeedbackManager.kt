/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.util.SparseIntArray
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.util.containsValue
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.soundeffect.SoundEffectManager
import splitties.systemservices.audioManager
import splitties.systemservices.vibrator
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Manage the key press effects, such as vibration, sound, speaking and so on.
 */
object InputFeedbackManager {
    private val keyboardPrefs = AppPrefs.defaultInstance().keyboard

    private var applicationContext: Context? = null
    private val callbackHandler by lazy { Handler(Looper.getMainLooper()) }
    private val speechRequests = FeedbackRequestDispatcher(
        isOwnerThread = { Looper.myLooper() == Looper.getMainLooper() },
        postToOwner = { request -> callbackHandler.post { request() } },
    )
    private val speech = FeedbackResource<TextToSpeech> { it.shutdown() }
    private val sounds = FeedbackResource<SoundPool> { it.release() }
    private data class PendingSpeech(val text: String, val onCommit: Boolean)
    private var pendingSpeech: PendingSpeech? = null

    private var effectPlayProgress = 0
    private val cachedSoundIds = SparseIntArray()

    private val loadedSounds = ConcurrentHashMap<String, Int>()
    private val readySounds = mutableSetOf<Int>()
    private var effectHash: Int? = null

    @MainThread
    fun init(context: Context) {
        resetSpeechRequests()
        applicationContext = context.applicationContext
        speech.init()
        sounds.init()
    }

    @MainThread
    private fun resetSpeechRequests() {
        speechRequests.invalidate()
        pendingSpeech = null
        speech.ready?.stop()
    }

    @MainThread
    private fun prepareSpeech(onCommit: Boolean) {
        val context = applicationContext ?: return
        try {
            val resource = speech.acquire(
                enabled = if (onCommit) speakOnCommit else speakOnKeyPress,
                create = { complete ->
                    TextToSpeech(context) { status ->
                        callbackHandler.post { complete(status == TextToSpeech.SUCCESS) }
                    }
                },
                onInitialized = { engine, ready ->
                    if (ready) speakPending(engine) else pendingSpeech = null
                },
            )
            if (resource == null) {
                pendingSpeech = null
            } else if (speech.ready === resource) {
                speakPending(resource)
            }
        } catch (e: Exception) {
            pendingSpeech = null
            Timber.e(e, "Error on initializing speech feedback")
        }
    }

    @MainThread
    private fun speakPending(engine: TextToSpeech) {
        val pending = pendingSpeech ?: return
        pendingSpeech = null
        if (if (pending.onCommit) speakOnCommit else speakOnKeyPress) {
            engine.speak(pending.text, TextToSpeech.QUEUE_FLUSH, null, "TrimeTTS")
        }
    }

    @MainThread
    private fun prepareSoundPool(): SoundPool? = try {
        sounds.acquire(
            enabled = applicationContext != null && soundOnKeyPress && soundEffectEnabled && soundVolume > 0,
            create = { complete ->
                SoundPool.Builder()
                    .setMaxStreams(3)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    ).build().also { pool ->
                        pool.setOnLoadCompleteListener { loadedPool, soundId, status ->
                            callbackHandler.post {
                                if (sounds.current === loadedPool && status == 0) readySounds.add(soundId)
                            }
                        }
                        complete(true)
                    }
            },
        )
    } catch (e: Exception) {
        Timber.e(e, "Error on initializing sound feedback")
        null
    }

    @MainThread
    private fun cacheSoundId() {
        if (!sounds.canAcquire || applicationContext == null || !soundOnKeyPress || !soundEffectEnabled || soundVolume <= 0) return

        if (SoundEffectManager.activeSoundEffect == null) {
            SoundEffectManager.init()
        }

        val paths = SoundEffectManager.activeAudioPaths
        val hash = paths.hashCode()

        if (hash == effectHash) return

        cachedSoundIds.clear()
        if (paths.isEmpty()) {
            effectHash = hash
            return
        }
        val pool = prepareSoundPool() ?: return

        paths.forEachIndexed { i, path ->
            val soundId = loadedSounds.getOrPut(path) { pool.load(path, 1) }
            if (soundId != 0 && !cachedSoundIds.containsValue(soundId)) {
                cachedSoundIds.put(i, soundId)
            }
        }

        effectHash = hash
    }

    @MainThread
    fun startInput() {
        resetSpeechRequests()
        cacheSoundId()
    }

    @MainThread
    fun reloadSoundEffects() {
        effectHash = null
        cacheSoundId()
    }

    private const val DEFAULT_CLICK_DURATION_MS = 12L

    private fun resolveVibrator(context: Context?): Vibrator {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context?.getSystemService(VibratorManager::class.java)
            if (manager != null) return manager.defaultVibrator
        }
        return vibrator
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun vibrateTouch(
        activeVibrator: Vibrator,
        effect: VibrationEffect,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs =
                VibrationAttributes
                    .Builder()
                    .setUsage(VibrationAttributes.USAGE_TOUCH)
                    .build()
            activeVibrator.vibrate(effect, attrs)
        } else {
            @Suppress("DEPRECATION")
            val audioAttrs =
                AudioAttributes
                    .Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            @Suppress("DEPRECATION")
            activeVibrator.vibrate(effect, audioAttrs)
        }
    }

    private val vibrateOnKeyPress by keyboardPrefs.vibrateOnKeyPress
    private val vibrationDuration by keyboardPrefs.vibrationDuration
    private val vibrationAmplitude by keyboardPrefs.vibrationAmplitude

    /**
     * Makes a key press vibration if the user has this feature enabled in the preferences.
     */
    fun keyPressVibrate(
        view: View,
        longPress: Boolean = false,
    ) {
        if (!vibrateOnKeyPress) return
        val duration = vibrationDuration.toLong()
        val amplitude = vibrationAmplitude
        val activeVibrator = resolveVibrator(applicationContext ?: view.context)
        if (!activeVibrator.hasVibrator()) return
        val supportsAmplitude =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activeVibrator.hasAmplitudeControl()

        runCatching {
            if (duration > 0L) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val effectiveAmplitude =
                        if (supportsAmplitude && amplitude in 1..255) {
                            amplitude
                        } else {
                            VibrationEffect.DEFAULT_AMPLITUDE
                        }
                    vibrateTouch(
                        activeVibrator,
                        VibrationEffect.createOneShot(duration, effectiveAmplitude),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    activeVibrator.vibrate(duration)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val effect =
                    if (supportsAmplitude && amplitude in 1..255) {
                        VibrationEffect.createOneShot(DEFAULT_CLICK_DURATION_MS, amplitude)
                    } else {
                        VibrationEffect.createPredefined(
                            if (longPress) {
                                VibrationEffect.EFFECT_HEAVY_CLICK
                            } else {
                                VibrationEffect.EFFECT_CLICK
                            },
                        )
                    }
                vibrateTouch(activeVibrator, effect)
            } else {
                val hfc =
                    if (longPress) {
                        HapticFeedbackConstants.LONG_PRESS
                    } else {
                        HapticFeedbackConstants.KEYBOARD_TAP
                    }
                val performed =
                    view.performHapticFeedback(hfc, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
                if (!performed) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val effectiveAmplitude =
                            if (supportsAmplitude && amplitude in 1..255) {
                                amplitude
                            } else {
                                VibrationEffect.DEFAULT_AMPLITUDE
                            }
                        vibrateTouch(
                            activeVibrator,
                            VibrationEffect.createOneShot(DEFAULT_CLICK_DURATION_MS, effectiveAmplitude),
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        activeVibrator.vibrate(DEFAULT_CLICK_DURATION_MS)
                    }
                }
            }
        }.onFailure {
            Timber.w(it, "Failed to perform key press vibration")
        }
    }

    private fun querySoundIndex(keyCode: Int): Int {
        val effect = SoundEffectManager.activeSoundEffect ?: return 0
        val sounds = effect.sound
        if (sounds.isEmpty()) return 0
        val melody = effect.melody
        return if (melody.isNotEmpty()) {
            val index = sounds.indexOf(melody[effectPlayProgress])
            effectPlayProgress = (effectPlayProgress + 1) % melody.size
            index
        } else {
            var index = 0
            for (key in effect.keyset) {
                val i = key.querySoundIndex(keyCode)
                if (i >= 0) {
                    index = i
                    break
                }
            }
            index
        }
    }

    private val soundOnKeyPress by keyboardPrefs.soundOnKeyPress
    private val soundEffectEnabled by keyboardPrefs.useCustomSoundEffect
    private val soundVolume by keyboardPrefs.soundVolume

    /**
     * Makes a key press sound if the user has this feature enabled in the preferences.
     */
    @MainThread
    fun keyPressSound(keyCode: Int = 0) {
        if (!soundOnKeyPress) return
        if (soundEffectEnabled) {
            if (soundVolume <= 0) return
            if (effectHash == null) cacheSoundId()
            val volume = soundVolume / 100f
            val index = querySoundIndex(keyCode)
            val soundId = cachedSoundIds[index]
            if (soundId in readySounds) sounds.ready?.play(soundId, volume, volume, 0, 0, 1f)
        } else {
            val effect =
                when (keyCode) {
                    KeyEvent.KEYCODE_SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
                    KeyEvent.KEYCODE_DEL -> AudioManager.FX_KEYPRESS_DELETE
                    KeyEvent.KEYCODE_ENTER -> AudioManager.FX_KEYPRESS_RETURN
                    else -> AudioManager.FX_KEYPRESS_STANDARD
                }
            val volume =
                if (soundVolume == 0) {
                    -1f
                } else {
                    soundVolume / 100f
                }
            audioManager.playSoundEffect(
                effect,
                volume,
            )
        }
    }

    private val speakOnKeyPress by keyboardPrefs.speakOnKeyPress
    private val speakOnCommit by keyboardPrefs.speakOnCommit

    fun keyPressSpeak(keyCode: Int) {
        speechRequests.dispatch {
            if (speakOnKeyPress) contentSpeakInternal(keyCode, onCommit = false)
        }
    }

    fun textCommitSpeak(text: String) {
        speechRequests.dispatch {
            if (speakOnCommit) contentSpeakInternal(text, onCommit = true)
        }
    }

    @MainThread
    private inline fun <reified T> contentSpeakInternal(content: T, onCommit: Boolean) {
        if (applicationContext == null) return
        val text =
            when {
                0 is T -> {
                    KeyEvent
                        .keyCodeToString(content as Int)
                        .replace("KEYCODE_", "")
                        .replace("_", " ")
                        .lowercase()
                }

                "" is T -> content as String

                else -> return
            }

        pendingSpeech = PendingSpeech(text, onCommit)
        prepareSpeech(onCommit)
    }

    @MainThread
    fun finishInput() {
        resetSpeechRequests()
        effectPlayProgress = 0
    }

    @MainThread
    fun destroy() {
        resetSpeechRequests()
        applicationContext = null
        speech.destroy()
        sounds.destroy()

        loadedSounds.clear()
        readySounds.clear()
        cachedSoundIds.clear()
        effectHash = null
    }
}
