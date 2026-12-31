package com.tonapp.melomind

import kotlin.math.*

/** Résultat complet d'une analyse de fenêtre EEG (toutes les ~100 ms) */
data class EegAnalysisResult(
    val p3Quality: Float,          // 0.0 (mauvais contact) à 1.0 (excellent)
    val p4Quality: Float,          // 0.0 à 1.0
    val isArtifact: Boolean,       // true si clignement / mâchoire / mouvement détecté
    val bandPowers: BandPowers,    // Puissances absolues et relatives des 5 bandes
    val alphaRatio: Float          // Ratio Alpha (8-12 Hz) pratique pour le feedback
)

data class BandPowers(
    val delta: Float,   // 1 - 4 Hz
    val theta: Float,   // 4 - 8 Hz
    val alpha: Float,   // 8 - 12 Hz
    val smr: Float,     // 12 - 15 Hz
    val beta: Float,    // 15 - 30 Hz
    val total: Float
)

/**
 * Moteur DSP pur Kotlin :
 * - Fenêtre glissante de 256 échantillons (~1.024 s à 250 Hz, puissance de 2 pour la FFT)
 * - Analyse déclenchée tous les 25 échantillons (~100 ms -> latence < 250 ms garantie)
 * - Détection d'artefacts et estimation de la qualité de contact (P3 / P4)
 */
class SignalProcessor(
    private val sampleRate: Float = 250f,
    private val fftSize: Int = 256,
    private val stepSize: Int = 25,
    private val artifactThresholdUv: Float = 100f
) {
    private val p3Buffer = FloatArray(fftSize)
    private val p4Buffer = FloatArray(fftSize)
    private var bufferIndex = 0
    private var samplesFilled = 0
    private var samplesSinceLastAnalysis = 0

    // Fenêtre de Hanning précalculée pour limiter les fuites spectrales
    private val hanningWindow = FloatArray(fftSize) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (fftSize - 1)))).toFloat()
    }

    var onAnalysisReady: ((EegAnalysisResult) -> Unit)? = null

    /** Ajoute une paire (P3, P4) en microvolts et déclenche l'analyse si stepSize est atteint */
    fun addSample(p3Uv: Float, p4Uv: Float) {
        p3Buffer[bufferIndex] = p3Uv
        p4Buffer[bufferIndex] = p4Uv
        bufferIndex = (bufferIndex + 1) % fftSize
        if (samplesFilled < fftSize) samplesFilled++

        samplesSinceLastAnalysis++
        if (samplesFilled == fftSize && samplesSinceLastAnalysis >= stepSize) {
            samplesSinceLastAnalysis = 0
            onAnalysisReady?.invoke(analyzeWindow())
        }
    }

    fun reset() {
        p3Buffer.fill(0f)
        p4Buffer.fill(0f)
        bufferIndex = 0
        samplesFilled = 0
        samplesSinceLastAnalysis = 0
    }

    private fun analyzeWindow(): EegAnalysisResult {
        val p3 = getOrderedBuffer(p3Buffer)
        val p4 = getOrderedBuffer(p4Buffer)

        // 1. Retrait de la composante continue (offset DC)
        val p3Centered = removeMean(p3)
        val p4Centered = removeMean(p4)

        // 2. Détection d'artefacts (pics de clignement / mâchoire)
        val p3MaxAbs = p3Centered.maxOfOrNull { abs(it) } ?: 0f
        val p4MaxAbs = p4Centered.maxOfOrNull { abs(it) } ?: 0f
        val isArtifact = (p3MaxAbs > artifactThresholdUv) || (p4MaxAbs > artifactThresholdUv)

        // 3. Calcul des spectres de puissance (FFT)
        val p3Spectrum = computePowerSpectrum(p3Centered)
        val p4Spectrum = computePowerSpectrum(p4Centered)

        // 4. Qualité du contact basée sur le bruit 50 Hz et l'amplitude physiologique
        val p3Quality = estimateChannelQuality(p3Centered, p3Spectrum)
        val p4Quality = estimateChannelQuality(p4Centered, p4Spectrum)

        // 5. Moyenne des puissances spectrales des 2 électrodes par bande
        val delta = (bandPower(p3Spectrum, 1f, 4f) + bandPower(p4Spectrum, 1f, 4f)) / 2f
        val theta = (bandPower(p3Spectrum, 4f, 8f) + bandPower(p4Spectrum, 4f, 8f)) / 2f
        val alpha = (bandPower(p3Spectrum, 8f, 12f) + bandPower(p4Spectrum, 8f, 12f)) / 2f
        val smr   = (bandPower(p3Spectrum, 12f, 15f) + bandPower(p4Spectrum, 12f, 15f)) / 2f
        val beta  = (bandPower(p3Spectrum, 15f, 30f) + bandPower(p4Spectrum, 15f, 30f)) / 2f
        val total = (delta + theta + alpha + smr + beta).coerceAtLeast(1e-6f)

        return EegAnalysisResult(
            p3Quality = p3Quality,
            p4Quality = p4Quality,
            isArtifact = isArtifact,
            bandPowers = BandPowers(delta, theta, alpha, smr, beta, total),
            alphaRatio = alpha / total
        )
    }

    private fun getOrderedBuffer(circular: FloatArray): FloatArray {
        val ordered = FloatArray(fftSize)
        for (i in 0 until fftSize) {
            ordered[i] = circular[(bufferIndex + i) % fftSize]
        }
        return ordered
    }

    private fun removeMean(data: FloatArray): FloatArray {
        val mean = data.average().toFloat()
        return FloatArray(data.size) { data[it] - mean }
    }

    private fun estimateChannelQuality(centered: FloatArray, spectrum: FloatArray): Float {
        // Écart-type (RMS) du signal
        val rms = sqrt(centered.map { it * it }.average()).toFloat()
        // Signal complètement plat (électrode débranchée) ou saturé (contact inexistant)
        if (rms < 1.0f || rms > 250f) return 0f

        // Ratio de bruit secteur 50 Hz par rapport à la bande EEG utile (1-30 Hz)
        val eegPower = bandPower(spectrum, 1f, 30f).coerceAtLeast(1e-6f)
        val noise50Hz = bandPower(spectrum, 48f, 52f)
        val noiseRatio = noise50Hz / eegPower

        // Conversion heuristique en score [0..1]
        return when {
            noiseRatio < 0.2f -> 1.0f
            noiseRatio < 0.5f -> 0.7f
            noiseRatio < 1.0f -> 0.4f
            else -> 0.1f
        }
    }

    private fun bandPower(spectrum: FloatArray, lowHz: Float, highHz: Float): Float {
        val freqResolution = sampleRate / fftSize
        val startBin = (lowHz / freqResolution).toInt().coerceAtLeast(1)
        val endBin = (highHz / freqResolution).toInt().coerceAtMost(spectrum.size - 1)
        if (endBin <= startBin) return 0f
        var sum = 0f
        for (k in startBin..endBin) {
            sum += spectrum[k]
        }
        return sum / (endBin - startBin + 1)
    }

    /** FFT radix-2 Cooley-Tukey itérative (très rapide, aucune dépendance externe) */
    private fun computePowerSpectrum(signal: FloatArray): FloatArray {
        val real = DoubleArray(fftSize) { (signal[it] * hanningWindow[it]).toDouble() }
        val imag = DoubleArray(fftSize) { 0.0 }

        // Bit-reversal
        var j = 0
        for (i in 0 until fftSize) {
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
            var m = fftSize shr 1
            while (m >= 1 && j >= m) {
                j -= m
                m = m shr 1
            }
            j += m
        }

        // Papillons FFT
        var len = 2
        while (len <= fftSize) {
            val angle = -2.0 * PI / len
            val wlenR = cos(angle)
            val wlenI = sin(angle)
            var i = 0
            while (i < fftSize) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until len / 2) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + len / 2] * wR - imag[i + k + len / 2] * wI
                    val vI = real[i + k + len / 2] * wI + imag[i + k + len / 2] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + len / 2] = uR - vR
                    imag[i + k + len / 2] = uI - vI
                    val nextWR = wR * wlenR - wI * wlenI
                    wI = wR * wlenI + wI * wlenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }

        val half = fftSize / 2
        return FloatArray(half) { k ->
            val mag2 = real[k] * real[k] + imag[k] * imag[k]
            (mag2 / (fftSize * fftSize)).toFloat()
        }
    }
}
