package com.whyfi.app.hunt

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Geiger-counter clicks: faster and higher the stronger the signal, silent
 * while the device isn't heard. [level] returns 0…1, or null for silence. */
class GeigerSound(private val level: () -> Float?) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.Default) { play() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun CoroutineScope.play() {
        val minBuffer = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    // Media volume: the sonification stream follows the ringer
                    // and is silent in silent mode, so the clicks went unheard.
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return
        try {
            track.play()
            val chunk = ShortArray(CHUNK)
            var untilClick = 0
            var clickLeft = 0
            var clickHz = 1000.0
            var clickPos = 0
            // One click right away, so switching the sound on is audible
            // even before the device is heard.
            var testClick = true
            while (isActive) {
                val l = level() ?: if (testClick) 0.3f.also { testClick = false } else null
                for (n in chunk.indices) {
                    if (clickLeft == 0 && l != null) {
                        if (untilClick <= 0) {
                            clickLeft = CLICK_SAMPLES
                            clickPos = 0
                            clickHz = 500.0 + 2_000.0 * l
                            val perSecond = 1.0 + 24.0 * l * l
                            // A little jitter, like the real thing.
                            untilClick = (RATE / perSecond * (0.8 + 0.4 * Math.random())).toInt()
                        } else untilClick--
                    }
                    chunk[n] = if (clickLeft > 0) {
                        val t = clickPos.toDouble() / RATE
                        clickPos++
                        clickLeft--
                        (sin(2 * PI * clickHz * t) * exp(-t * 500) * 22_000).toInt().toShort()
                    } else 0
                }
                track.write(chunk, 0, chunk.size)
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private companion object {
        const val RATE = 22_050
        const val CHUNK = RATE / 50  // 20 ms
        const val CLICK_SAMPLES = RATE / 100  // 10 ms
    }
}
