package com.cineraw.app.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaActionSound
import android.media.SoundPool
import com.cineraw.app.R

/**
 * Plays the capture sound chosen in settings.
 *
 * Built-in styles go through SoundPool, so they follow the device's system volume. [SYSTEM]
 * plays the platform shutter sound through MediaActionSound, which is always played at the
 * system's own level (it ignores the volume keys). Burst shots play the same sound.
 */
class ShutterSound(context: Context) {

    private val pool: SoundPool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()

    /** SoundPool sample id per option; 0 when not loaded. */
    private val sampleIds = IntArray(COUNT)
    private var platform: MediaActionSound? = null

    init {
        sampleIds[CLASSIC] = pool.load(context, R.raw.shutter_classic, 1)
        sampleIds[SOFT] = pool.load(context, R.raw.shutter_soft, 1)
        sampleIds[CRISP] = pool.load(context, R.raw.shutter_crisp, 1)
        sampleIds[SAMSUNG] = pool.load(context, R.raw.shutter_samsung, 1)
    }

    fun play(option: Int) {
        when (option) {
            CLASSIC, SOFT, CRISP, SAMSUNG -> {
                val id = sampleIds[option]
                if (id != 0) pool.play(id, 1f, 1f, 1, 0, 1f)
            }
            SYSTEM -> {
                val sound = platform ?: MediaActionSound().also {
                    it.load(MediaActionSound.SHUTTER_CLICK)
                    platform = it
                }
                sound.play(MediaActionSound.SHUTTER_CLICK)
            }
            // OFF: silent.
        }
    }

    fun release() {
        pool.release()
        platform?.release()
        platform = null
    }

    companion object {
        const val OFF = 0
        const val CLASSIC = 1
        const val SOFT = 2
        const val CRISP = 3
        const val SAMSUNG = 4
        const val SYSTEM = 5
        const val COUNT = 6
    }
}
