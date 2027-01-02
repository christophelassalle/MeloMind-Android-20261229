package com.tonapp.melomind

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import java.io.File

/** Représente une piste audio trouvée dans Music/MeloMind/Sound_universe/ */
data class SoundUniverseTrack(
    val displayName: String,
    val file: File
)

class AudioFeedbackManager(private val context: Context) {

    private var mediaPlayer: MediaPlayer? = null
    private var voicePlayer: MediaPlayer? = null
    private var currentVolume: Float = 0.5f

    var selectedUri: Uri? = null
        private set
    var selectedFile: File? = null
        private set

    /** Empêche les sons d'électrodes de couper la voix de calibration */
    var isCalibrationAudioActive: Boolean = false
        private set

    val isPlaying: Boolean
        get() = try { mediaPlayer?.isPlaying == true } catch (_: Throwable) { false }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var calibrationTickRunnable: Runnable? = null

    // --- 1. Boucle musicale principale (Sound_universe / Fichier local) ---

    fun setAudioUri(uri: Uri) {
        stopMusic()
        selectedUri = uri
        selectedFile = null
        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(buildMediaAttributes())
                setDataSource(context, uri)
                isLooping = true
                setVolume(currentVolume, currentVolume)
                prepare()
            }
        } catch (_: Throwable) {
            mediaPlayer = null
        }
    }

    fun setAudioFile(file: File) {
        stopMusic()
        selectedFile = file
        selectedUri = Uri.fromFile(file)
        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(buildMediaAttributes())
                setDataSource(file.absolutePath)
                isLooping = true
                setVolume(currentVolume, currentVolume)
                prepare()
            }
        } catch (_: Throwable) {
            mediaPlayer = null
        }
    }

    fun listSoundUniverseTracks(): List<SoundUniverseTrack> {
        return try {
            val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            val universeDir = File(musicDir, "MeloMind/Sound_universe")
            if (!universeDir.exists() || !universeDir.isDirectory) return emptyList()

            val validExtensions = setOf("mp3", "wav", "ogg", "m4a")
            universeDir.walkTopDown()
                .filter { it.isFile && it.extension.lowercase() in validExtensions }
                .sortedBy { it.absolutePath }
                .map { file ->
                    val parentName = file.parentFile?.name?.takeIf { it != "Sound_universe" }
                    val label = if (parentName != null) {
                        "$parentName / ${file.nameWithoutExtension}"
                    } else {
                        file.nameWithoutExtension
                    }
                    SoundUniverseTrack(displayName = label, file = file)
                }
                .toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun start() {
        try { mediaPlayer?.let { if (!it.isPlaying) it.start() } } catch (_: Throwable) { }
    }

    fun pause() {
        try { mediaPlayer?.let { if (it.isPlaying) it.pause() } } catch (_: Throwable) { }
    }

    fun stop() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.pause()
                it.seekTo(0)
            }
        } catch (_: Throwable) { }
    }

    private fun stopMusic() {
        try { mediaPlayer?.stop() } catch (_: Throwable) { }
        try { mediaPlayer?.release() } catch (_: Throwable) { }
        mediaPlayer = null
    }

    fun updateVolume(targetVolume: Float, isArtifact: Boolean) {
        val safeTarget = if (isArtifact) 0.1f else targetVolume.coerceIn(0.1f, 1.0f)
        currentVolume = currentVolume * 0.7f + safeTarget * 0.3f
        try { mediaPlayer?.setVolume(currentVolume, currentVolume) } catch (_: Throwable) { }
    }

    // --- 2. Voix & bruitages (assets/audio/ + Music/MeloMind/) ---

    fun playAssetSound(assetPath: String, onComplete: (() -> Unit)? = null): Boolean {
        stopVoice()
        return try {
            val afd = context.assets.openFd(assetPath)
            voicePlayer = MediaPlayer().apply {
                setAudioAttributes(buildMediaAttributes())
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                setVolume(1.0f, 1.0f)
                setOnCompletionListener {
                    mainHandler.post {
                        stopVoice()
                        onComplete?.invoke()
                    }
                }
                prepare()
                start()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun playExternalMeloMindSound(fileName: String, onComplete: (() -> Unit)? = null): Boolean {
        return try {
            val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            val rootDir = File(musicDir, "MeloMind")
            if (!rootDir.exists() || !rootDir.isDirectory) return false

            val foundFile = rootDir.walkTopDown()
                .firstOrNull { it.isFile && it.name.equals(fileName, ignoreCase = true) }
                ?: return false

            stopVoice()
            voicePlayer = MediaPlayer().apply {
                setAudioAttributes(buildMediaAttributes())
                setDataSource(foundFile.absolutePath)
                setVolume(1.0f, 1.0f)
                setOnCompletionListener {
                    mainHandler.post {
                        stopVoice()
                        onComplete?.invoke()
                    }
                }
                prepare()
                start()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun stopVoice() {
        try { voicePlayer?.stop() } catch (_: Throwable) { }
        try { voicePlayer?.release() } catch (_: Throwable) { }
        voicePlayer = null
    }

    /** Joué dès l'ouverture de l'application pour inviter à scanner/connecter le casque */
    fun playWelcomeScanVoice() {
        if (isCalibrationAudioActive) return
        if (!playAssetSound("audio/01_first_connection_fr.mp3")) {
            playAssetSound("audio/02_other_connection_1_fr.mp3")
        }
    }

    /** Joué dès que le casque est détecté lors du scan (avec bip de secours garanti) */
    fun playDeviceDetectedSound() {
        if (isCalibrationAudioActive) return
        if (playAssetSound("audio/bonus_unlock.wav")) return
        if (playExternalMeloMindSound("bonus_unlock.wav")) return

        val foundInRewards = try {
            val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            val rewardsDir = File(musicDir, "MeloMind/Rewards")
            if (rewardsDir.exists() && rewardsDir.isDirectory) {
                val validExt = setOf("wav", "mp3", "ogg", "m4a")
                val file = rewardsDir.walkTopDown()
                    .firstOrNull { it.isFile && it.extension.lowercase() in validExt }
                if (file != null) playExternalMeloMindSound(file.name) else false
            } else false
        } catch (_: Throwable) {
            false
        }

        if (!foundInRewards) {
            playSafeBeep(ToneGenerator.TONE_PROP_BEEP, 180)
        }
    }

    /** Joué dès que le casque est connecté en BLE (avec bip de secours garanti) */
    fun playConnectionVoice() {
        if (isCalibrationAudioActive) return
        val played = playAssetSound("audio/02_other_connection_1_fr.mp3")
            || playAssetSound("audio/01_first_connection_fr.mp3")
        if (!played) {
            playSafeBeep(ToneGenerator.TONE_PROP_ACK, 250)
        }
    }

    fun playHeadsetAdjustmentVoice() {
        if (isCalibrationAudioActive) return
        playAssetSound("audio/18_headset_adjustment_fr.mp3")
    }

    /** Ne se déclenche jamais pendant la calibration pour ne pas couper la voix */
    fun playSensorOkSound(isLeft: Boolean) {
        if (isCalibrationAudioActive) return
        val fileName = if (isLeft) "sensor_ok_gauche_haut.wav" else "sensor_ok_droite_haut.wav"
        val played = playAssetSound("audio/$fileName") || playExternalMeloMindSound(fileName)
        if (!played) {
            playSafeBeep(ToneGenerator.TONE_PROP_BEEP2, 120)
        }
    }

    // --- 3. Séquence de calibration 100 % thread-safe ---

    fun startCalibrationAudioSequence() {
        stopCalibrationAudioSequence()
        isCalibrationAudioActive = true
        val played = playAssetSound(
            assetPath = "audio/19_calibration_fr.mp3",
            onComplete = {
                if (isCalibrationAudioActive) {
                    startCalibrationTickLoop()
                }
            }
        )
        if (!played) {
            startCalibrationTickLoop()
        }
    }

    private fun startCalibrationTickLoop() {
        stopCalibrationTickLoopOnly()
        val runnable = object : Runnable {
            override fun run() {
                if (!isCalibrationAudioActive) return
                playSafeBeep(ToneGenerator.TONE_PROP_BEEP, 120)
                mainHandler.postDelayed(this, 4000L)
            }
        }
        calibrationTickRunnable = runnable
        mainHandler.post(runnable)
    }

    private fun stopCalibrationTickLoopOnly() {
        calibrationTickRunnable?.let { mainHandler.removeCallbacks(it) }
        calibrationTickRunnable = null
    }

    fun stopCalibrationAudioSequence() {
        isCalibrationAudioActive = false
        stopCalibrationTickLoopOnly()
        stopVoice()
    }

    /** Double bip doux à la fin exacte de la calibration (sans jamais crasher) */
    fun playCalibrationEndTone() {
        stopCalibrationAudioSequence()
        mainHandler.post {
            playSafeBeep(ToneGenerator.TONE_PROP_ACK, 220)
            mainHandler.postDelayed({
                playSafeBeep(ToneGenerator.TONE_PROP_ACK, 300)
            }, 300L)
        }
    }

    private fun playSafeBeep(toneType: Int, durationMs: Int) {
        var tg: ToneGenerator? = null
        try {
            tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(toneType, durationMs)
            mainHandler.postDelayed({
                try { tg.release() } catch (_: Throwable) { }
            }, durationMs.toLong() + 150L)
        } catch (_: Throwable) {
            try { tg?.release() } catch (_: Throwable) { }
        }
    }

    private fun buildMediaAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    fun stopAndRelease() {
        stopCalibrationAudioSequence()
        stopMusic()
    }
}
