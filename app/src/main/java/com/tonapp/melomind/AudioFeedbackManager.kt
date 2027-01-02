package com.tonapp.melomind

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Représente une piste audio trouvée dans Music/MeloMind/Sound_universe/ */
data class SoundUniverseTrack(
    val displayName: String,
    val file: File
)

class AudioFeedbackManager(private val context: Context) {

    // Lecteur principal pour la boucle musicale (Sound_universe ou MP3 choisi)
    private var mediaPlayer: MediaPlayer? = null
    // Lecteur secondaire pour les voix de guidage et validations (assets/audio/ ou Music/MeloMind/)
    private var voicePlayer: MediaPlayer? = null

    private var currentVolume: Float = 0.5f
    var selectedUri: Uri? = null
        private set
    var selectedFile: File? = null
        private set

    val isPlaying: Boolean
        get() = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }

    private val toneScope = CoroutineScope(Dispatchers.IO)
    private var calibrationLoopJob: Job? = null

    // --- 1. Gestion de la boucle audio principale (Sound_universe / Fichier local) ---

    fun setAudioUri(uri: Uri) {
        stopAndRelease()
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
        } catch (_: Exception) {
            mediaPlayer = null
        }
    }

    fun setAudioFile(file: File) {
        stopAndRelease()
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
        } catch (_: Exception) {
            mediaPlayer = null
        }
    }

    /** Scanne récursivement Music/MeloMind/Sound_universe/ pour lister tous les audios */
    fun listSoundUniverseTracks(): List<SoundUniverseTrack> {
        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val universeDir = File(musicDir, "MeloMind/Sound_universe")
        if (!universeDir.exists() || !universeDir.isDirectory) return emptyList()

        val validExtensions = setOf("mp3", "wav", "ogg", "m4a")
        return universeDir.walkTopDown()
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
    }

    fun start() {
        try {
            mediaPlayer?.let { if (!it.isPlaying) it.start() }
        } catch (_: Exception) { }
    }

    fun pause() {
        try {
            mediaPlayer?.let { if (it.isPlaying) it.pause() }
        } catch (_: Exception) { }
    }

    fun stop() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.pause()
                it.seekTo(0)
            }
        } catch (_: Exception) { }
    }

    fun updateVolume(targetVolume: Float, isArtifact: Boolean) {
        val safeTarget = if (isArtifact) 0.1f else targetVolume.coerceIn(0.1f, 1.0f)
        currentVolume = currentVolume * 0.7f + safeTarget * 0.3f
        try {
            mediaPlayer?.setVolume(currentVolume, currentVolume)
        } catch (_: Exception) { }
    }

    // --- 2. Lecture des voix & bruitages (assets/audio/ + repli Music/MeloMind/) ---

    /** Joue un fichier depuis assets/ (ex: "audio/19_calibration_fr.mp3"). Retourne true si trouvé. */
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
                    stopVoice()
                    onComplete?.invoke()
                }
                prepare()
                start()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Cherche et joue un fichier par son nom dans Music/MeloMind/ (récursif). */
    private fun playExternalMeloMindSound(fileName: String, onComplete: (() -> Unit)? = null): Boolean {
        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val rootDir = File(musicDir, "MeloMind")
        if (!rootDir.exists() || !rootDir.isDirectory) return false

        val foundFile = rootDir.walkTopDown()
            .firstOrNull { it.isFile && it.name.equals(fileName, ignoreCase = true) }
            ?: return false

        stopVoice()
        return try {
            voicePlayer = MediaPlayer().apply {
                setAudioAttributes(buildMediaAttributes())
                setDataSource(foundFile.absolutePath)
                setVolume(1.0f, 1.0f)
                setOnCompletionListener {
                    stopVoice()
                    onComplete?.invoke()
                }
                prepare()
                start()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun stopVoice() {
        try { voicePlayer?.stop() } catch (_: Exception) { }
        try { voicePlayer?.release() } catch (_: Exception) { }
        voicePlayer = null
    }

    /** Joue un son court depuis Music/MeloMind/Rewards/ lors de la détection du casque au scan */
    fun playDeviceDetectedSound() {
        if (playAssetSound("audio/bonus_unlock.wav")) return
        if (playExternalMeloMindSound("bonus_unlock.wav")) return

        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val rewardsDir = File(musicDir, "MeloMind/Rewards")
        if (rewardsDir.exists() && rewardsDir.isDirectory) {
            val validExt = setOf("wav", "mp3", "ogg", "m4a")
            val firstReward = rewardsDir.walkTopDown()
                .firstOrNull { it.isFile && it.extension.lowercase() in validExt }
            if (firstReward != null) {
                playExternalMeloMindSound(firstReward.name)
            }
        }
    }

    fun playConnectionVoice() {
        if (!playAssetSound("audio/01_first_connection_fr.mp3")) {
            playAssetSound("audio/02_other_connection_1_fr.mp3")
        }
    }

    fun playHeadsetAdjustmentVoice() {
        playAssetSound("audio/18_headset_adjustment_fr.mp3")
    }

    /** Son de validation quand l'électrode P3 (gauche) ou P4 (droite) passe au vert (≥ 70 %). */
    fun playSensorOkSound(isLeft: Boolean) {
        val fileName = if (isLeft) {
            "sensor_ok_gauche_haut.wav"
        } else {
            "sensor_ok_droite_haut.wav"
        }
        if (!playAssetSound("audio/$fileName")) {
            playExternalMeloMindSound(fileName)
        }
    }

    // --- 3. Séquence audio de calibration (Voix puis carillon continu jusqu'à la fin) ---

    fun startCalibrationAudioSequence() {
        stopCalibrationAudioSequence()
        val played = playAssetSound(
            assetPath = "audio/19_calibration_fr.mp3",
            onComplete = { startCalibrationChimeLoop() }
        )
        if (!played) {
            startCalibrationChimeLoop()
        }
    }

    private fun startCalibrationChimeLoop() {
        calibrationLoopJob?.cancel()
        calibrationLoopJob = toneScope.launch {
            while (isActive) {
                playChimeSafe(freqHz = 432.0, durationMs = 650, volume = 0.25f)
                delay(3500L)
            }
        }
    }

    fun stopCalibrationAudioSequence() {
        calibrationLoopJob?.cancel()
        calibrationLoopJob = null
        stopVoice()
    }

    /** Double carillon doux à la fin exacte de la calibration (sécurisé contre tout crash) */
    fun playCalibrationEndTone() {
        stopCalibrationAudioSequence()
        toneScope.launch {
            playChimeSafe(freqHz = 528.0, durationMs = 500, volume = 0.35f)
            delay(180L)
            playChimeSafe(freqHz = 660.0, durationMs = 800, volume = 0.35f)
        }
    }

    private fun playChimeSafe(freqHz: Double, durationMs: Int, volume: Float) {
        var track: AudioTrack? = null
        try {
            val sampleRate = 22050
            val numSamples = (sampleRate * durationMs) / 1000
            val samples = ShortArray(numSamples)

            for (i in 0 until numSamples) {
                val t = i.toDouble() / sampleRate
                val attack = (i.toDouble() / (sampleRate * 0.04)).coerceAtMost(1.0)
                val decay = exp(-3.5 * t / (durationMs / 1000.0))
                val wave = sin(2.0 * PI * freqHz * t) * attack * decay * volume
                samples[i] = (wave * Short.MAX_VALUE).toInt().toShort()
            }

            track = AudioTrack.Builder()
                .setAudioAttributes(buildMediaAttributes())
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
        } catch (_: Throwable) {
            // Attrape toute exception ou erreur native AudioTrack pour éviter un crash de l'app
        } finally {
            try { track?.stop() } catch (_: Throwable) { }
            try { track?.release() } catch (_: Throwable) { }
        }
    }

    private fun buildMediaAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    fun stopAndRelease() {
        stopCalibrationAudioSequence()
        try { mediaPlayer?.stop() } catch (_: Exception) { }
        try { mediaPlayer?.release() } catch (_: Exception) { }
        mediaPlayer = null
    }
}
