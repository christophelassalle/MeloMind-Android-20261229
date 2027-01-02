package com.tonapp.melomind

import kotlin.math.roundToInt

enum class TargetBand { ALPHA, SMR, THETA }
enum class ThresholdMode { ADAPTIVE, MANUAL }

data class CalibrationResult(
    val band: TargetBand,
    val threshold: Float,
    val average: Float,
    val min: Float,
    val max: Float,
    val validSamples: Int,
    val totalDurationSeconds: Int
)

data class FeedbackState(
    val score: Float,              // 0.0 à 1.0 (puissance normalisée pour le volume audio)
    val isRewarding: Boolean,      // true si au-dessus du seuil ET sans artefact
    val currentThreshold: Float,   // Seuil actif
    val successRate: Float,        // Taux de réussite récent (0.0 à 1.0)
    val isCalibrating: Boolean,
    val calibrationProgress: Float // 0.0 à 1.0
)

class NeurofeedbackEngine(
    private val targetSuccessRate: Float = 0.75f, // Cible 75 % (zone optimale 70-80 %)
    private val historyWindowSize: Int = 100      // ~10 s (à 10 analyses/seconde)
) {
    var targetBand: TargetBand = TargetBand.ALPHA
    var thresholdMode: ThresholdMode = ThresholdMode.ADAPTIVE
    var manualThreshold: Float = 0.25f

    var onCalibrationFinished: ((CalibrationResult) -> Unit)? = null
    var lastCalibrationResult: CalibrationResult? = null
        private set

    private var currentThreshold: Float = 0.25f
    private var lastValidScore: Float = 0.5f

    private val recentValues = ArrayDeque<Float>()
    private val recentRewards = ArrayDeque<Boolean>()

    private var isCalibrating = false
    private var calibrationSamples = mutableListOf<Float>()
    private var calibrationTargetCount = 300 // ~30 secondes à 10 Hz
    private var calibrationDurationSeconds = 30

    fun startCalibration(durationSeconds: Int = 30) {
        calibrationSamples.clear()
        calibrationDurationSeconds = durationSeconds
        calibrationTargetCount = (durationSeconds * 10).coerceAtLeast(10)
        isCalibrating = true
    }

    fun stopCalibration() {
        isCalibrating = false
    }

    fun reset() {
        recentValues.clear()
        recentRewards.clear()
        calibrationSamples.clear()
        isCalibrating = false
        lastValidScore = 0.5f
    }

    fun process(analysis: EegAnalysisResult): FeedbackState {
        val rawValue = extractBandRatio(analysis.bandPowers)

        // Gel immédiat en cas d'artefact : on n'entraîne pas le cerveau sur du bruit
        if (analysis.isArtifact) {
            return FeedbackState(
                score = lastValidScore,
                isRewarding = false,
                currentThreshold = currentThreshold,
                successRate = computeSuccessRate(),
                isCalibrating = isCalibrating,
                calibrationProgress = if (isCalibrating) {
                    (calibrationSamples.size.toFloat() / calibrationTargetCount).coerceIn(0f, 1f)
                } else 0f
            )
        }

        // Phase de calibration
        if (isCalibrating) {
            calibrationSamples.add(rawValue)
            val progress = (calibrationSamples.size.toFloat() / calibrationTargetCount).coerceIn(0f, 1f)
            if (calibrationSamples.size >= calibrationTargetCount) {
                val sorted = calibrationSamples.sorted()
                val idx = ((1f - targetSuccessRate) * (sorted.size - 1)).roundToInt()
                    .coerceIn(0, sorted.lastIndex)
                val computedThreshold = sorted[idx]
                val avg = sorted.average().toFloat()

                currentThreshold = computedThreshold
                manualThreshold = computedThreshold
                isCalibrating = false

                val result = CalibrationResult(
                    band = targetBand,
                    threshold = computedThreshold,
                    average = avg,
                    min = sorted.first(),
                    max = sorted.last(),
                    validSamples = sorted.size,
                    totalDurationSeconds = calibrationDurationSeconds
                )
                lastCalibrationResult = result
                onCalibrationFinished?.invoke(result)
            }
            return FeedbackState(
                score = 0.5f,
                isRewarding = false,
                currentThreshold = currentThreshold,
                successRate = 0f,
                isCalibrating = true,
                calibrationProgress = progress
            )
        }

        // Historique glissant
        recentValues.addLast(rawValue)
        if (recentValues.size > historyWindowSize) recentValues.removeFirst()

        // Ajustement du seuil selon le mode choisi
        currentThreshold = when (thresholdMode) {
            ThresholdMode.MANUAL -> manualThreshold
            ThresholdMode.ADAPTIVE -> {
                if (recentValues.size >= 30) {
                    val sorted = recentValues.sorted()
                    val idx = ((1f - targetSuccessRate) * (sorted.size - 1)).roundToInt()
                        .coerceIn(0, sorted.lastIndex)
                    currentThreshold * 0.85f + sorted[idx] * 0.15f
                } else {
                    currentThreshold
                }
            }
        }

        val isRewarding = rawValue >= currentThreshold
        recentRewards.addLast(isRewarding)
        if (recentRewards.size > historyWindowSize) recentRewards.removeFirst()

        val normalized = if (currentThreshold > 1e-5f) {
            (rawValue / (currentThreshold * 1.5f)).coerceIn(0.15f, 1.0f)
        } else {
            0.5f
        }
        lastValidScore = lastValidScore * 0.7f + normalized * 0.3f

        return FeedbackState(
            score = lastValidScore,
            isRewarding = isRewarding,
            currentThreshold = currentThreshold,
            successRate = computeSuccessRate(),
            isCalibrating = false,
            calibrationProgress = 1f
        )
    }

    private fun extractBandRatio(bp: BandPowers): Float {
        val total = bp.total.coerceAtLeast(1e-6f)
        return when (targetBand) {
            TargetBand.ALPHA -> bp.alpha / total
            TargetBand.SMR -> bp.smr / total
            TargetBand.THETA -> bp.theta / total
        }
    }

    private fun computeSuccessRate(): Float {
        if (recentRewards.isEmpty()) return 0f
        val count = recentRewards.count { it }
        return count.toFloat() / recentRewards.size
    }
}
