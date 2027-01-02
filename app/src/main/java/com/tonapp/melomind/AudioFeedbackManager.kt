package com.tonapp.melomind

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class AudioFeedbackManager(private val context: Context) {

    private var mediaPlayer: MediaPlayer? = null
    private var currentVolume: Float = 0.5f
    var selectedUri: Uri? = null
        private set
    val isPlaying: Boolean
        get() = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }

    private val toneScope = CoroutineScope(Dispatchers.Default)

    fun setAudioUri(uri: Uri) {
        stopAndRelease()
        selectedUri = uri
        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(context, uri)
                isLooping = true
                setVolume(currentVolume, currentVolume)
                prepare()
            }
        } catch (_: Exception) {
            mediaPlayer = null
        }
    }

    fun start() {
        try {
            mediaPlayer?.let {
                if (!it.isPlaying) it.start()
            }
        } catch (_: Exception) {
        }
    }

    fun pause() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.pause()
            }
        } catch (_: Exception) {
        }
    }

    /** Met en pause et remet la piste audio au tout début */
    fun stop() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.pause()
                it.seekTo(0)
            }
        } catch (_: Exception) {
        }
    }

    /** Module le volume de manière douce (faible latence, sans coupure sèche) */
    fun updateVolume(targetVolume: Float, isArtifact: Boolean) {
        val safeTarget = if (isArtifact) 0.1f else targetVolume.coerceIn(0.1f, 1.0f)
        currentVolume = currentVolume * 0.7f + safeTarget * 0.3f
        try {
            mediaPlayer?.setVolume(currentVolume, currentVolume)
        } catch (_: Exception) {
        }
    }

    /** Signal audio doux au début de la calibration (432 Hz, enveloppe progressive) */
    fun playCalibrationStartTone() {
        toneScope.launch {
            playChime(freqHz = 432.0, durationMs = 700, volume = 0.35f)
        }
    }

    /** Double carillon doux à la fin exacte de la calibration (528 Hz puis 660 Hz) */
    fun playCalibrationEndTone() {
        toneScope.launch {
            playChime(freqHz = 528.0, durationMs = 550, volume = 0.4f)
            Thread.sleep(200)
            playChime(freqHz = 660.0, durationMs = 850, volume = 0.4f)
        }
    }

    private fun playChime(freqHz: Double, durationMs: Int, volume: Float) {
        val sampleRate = 44100
        val numSamples = (sampleRate * durationMs) / 1000
        val samples = ShortArray(numSamples)

        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            // Attaque douce sur 30 ms + décroissance exponentielle naturelle (effet bol/carillon)
            val attack = (i.toDouble() / (sampleRate * 0.03)).coerceAtMost(1.0)
            val decay = exp(-3.5 * t / (durationMs / 1000.0))
            val wave = sin(2.0 * PI * freqHz * t) * attack * decay * volume
            samples[i] = (wave * Short.MAX_VALUE).toInt().toShort()
        }

        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(durationMs.toLong() + 100L)
            track.release()
        } catch (_: Exception) {
        }
    }

    fun stopAndRelease() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }
}
