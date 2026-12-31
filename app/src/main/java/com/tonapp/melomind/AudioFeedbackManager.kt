package com.tonapp.melomind

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri

class AudioFeedbackManager(private val context: Context) {

    private var mediaPlayer: MediaPlayer? = null
    private var currentVolume: Float = 0.5f
    var selectedUri: Uri? = null
        private set

    fun setAudioUri(uri: Uri) {
        stopAndRelease()
        selectedUri = uri
        try {
            mediaPlayer = MediaPlayer().apply {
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
