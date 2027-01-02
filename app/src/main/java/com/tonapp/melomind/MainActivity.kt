package com.tonapp.melomind

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {

    private lateinit var bleManager: MelomindBleManager
    private val signalProcessor = SignalProcessor()
    private val neurofeedbackEngine = NeurofeedbackEngine()
    private lateinit var dataExporter: DataExporter
    private lateinit var audioManager: AudioFeedbackManager

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    // États UI
    private var selectedTab by mutableStateOf(0)
    private var statusText by mutableStateOf("Prêt à scanner")
    private var foundDevice by mutableStateOf<BluetoothDevice?>(null)
    private var isConnected by mutableStateOf(false)
    private var isStreaming by mutableStateOf(false)

    private var lastP3 by mutableStateOf(0f)
    private var lastP4 by mutableStateOf(0f)
    private var latestAnalysis by mutableStateOf<EegAnalysisResult?>(null)
    private var latestFeedback by mutableStateOf<FeedbackState?>(null)
    private var calibrationResult by mutableStateOf<CalibrationResult?>(null)

    private var targetBand by mutableStateOf(TargetBand.ALPHA)
    private var thresholdMode by mutableStateOf(ThresholdMode.ADAPTIVE)
    private var manualThreshold by mutableStateOf(0.25f)

    private var isRecordingCsv by mutableStateOf(false)
    private var lastCsvPath by mutableStateOf("")
    private var oscEnabled by mutableStateOf(false)
    private var oscHost by mutableStateOf("192.168.1.10")
    private var oscPort by mutableStateOf("4545")

    private var audioFileName by mutableStateOf("Aucun fichier audio sélectionné")
    private var isAudioPlaying by mutableStateOf(false)
    private var wasP3Ok = false
    private var wasP4Ok = false
    private var universeTracks by mutableStateOf<List<SoundUniverseTrack>>(emptyList())
    private var universeDropdownExpanded by mutableStateOf(false)

    private val requestBluetoothPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startScan() }

    private val requestAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshUniverseTracks() }

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            audioManager.setAudioUri(uri)
            audioFileName = uri.lastPathSegment ?: "Audio chargé"
            if (isStreaming) {
                audioManager.start()
                isAudioPlaying = audioManager.isPlaying
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        dataExporter = DataExporter(this)
        audioManager = AudioFeedbackManager(this)
        refreshUniverseTracks()
        audioManager.playWelcomeScanVoice()

        // Fin de calibration sécurisée : affichage du résultat + double bip/carillon
        neurofeedbackEngine.onCalibrationFinished = { result ->
            runOnUiThread {
                try {
                    calibrationResult = result
                    manualThreshold = result.threshold
                    statusText = "Calibration terminée (${result.band.name}) !"
                    audioManager.playCalibrationEndTone()
                } catch (t: Throwable) {
                    statusText = "Calibration terminée (erreur audio : ${t.message})"
                }
            }
        }

        // Pipeline DSP -> Neurofeedback -> Audio -> Export
        signalProcessor.onAnalysisReady = { analysis ->
            val feedback = neurofeedbackEngine.process(analysis)

            // Sons de validation quand P3 (gauche) ou P4 (droite) passe au vert (≥ 70 %)
            val p3Ok = analysis.p3Quality >= 0.7f
            val p4Ok = analysis.p4Quality >= 0.7f
            if (p3Ok && !wasP3Ok) {
                audioManager.playSensorOkSound(isLeft = true)
            }
            if (p4Ok && !wasP4Ok) {
                audioManager.playSensorOkSound(isLeft = false)
            }
            wasP3Ok = p3Ok
            wasP4Ok = p4Ok

            audioManager.updateVolume(feedback.score, analysis.isArtifact)

            if (dataExporter.isOscEnabled) {
                val bp = analysis.bandPowers
                dataExporter.sendOscFloats(
                    "/melomind/bands",
                    floatArrayOf(bp.delta, bp.theta, bp.alpha, bp.smr, bp.beta)
                )
                dataExporter.sendOscFloats(
                    "/melomind/score",
                    floatArrayOf(feedback.score, if (analysis.isArtifact) 1f else 0f)
                )
            }

            runOnUiThread {
                latestAnalysis = analysis
                latestFeedback = feedback
            }
        }

        // Pipeline BLE -> SignalProcessor + CSV + OSC brut
        bleManager = MelomindBleManager(this).apply {
            onEegSamplesReceived = { samples ->
                val now = System.currentTimeMillis()
                for (sample in samples) {
                    signalProcessor.addSample(sample.first, sample.second)
                    if (data
