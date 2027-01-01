package com.tonapp.melomind

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri

class AudioFeedbackManager(private val context: Context) {

    private var mediaPlayer: MediaPlayer? = null
    private var currentVolume: Float = 0.5f
    var selectedUri: Uri? = null
        private set
    val isPlaying: Boolean
        get() = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }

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
