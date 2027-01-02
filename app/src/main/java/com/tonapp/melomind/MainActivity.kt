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

        // Fin de calibration sécurisée : affichage du résultat + double bip
        neurofeedbackEngine.onCalibrationFinished = { result ->
            runOnUiThread {
                try {
                    calibrationResult = result
                    manualThreshold = result.threshold
                    statusText = "Calibration terminée (${result.band.name}) !"
                    audioManager.playCalibrationEndTone()
                } catch (t: Throwable) {
                    statusText = "Calibration terminée (erreur : ${t.message})"
                }
            }
        }

        // Pipeline DSP -> Neurofeedback -> Audio -> Export
        signalProcessor.onAnalysisReady = { analysis ->
            try {
                val feedback = neurofeedbackEngine.process(analysis)

                // On ne joue les sons d'électrodes QUE hors calibration
                if (!feedback.isCalibrating && !audioManager.isCalibrationAudioActive) {
                    val p3Ok = analysis.p3Quality >= 0.7f
                    val p4Ok = analysis.p4Quality >= 0.7f
                    if (p3Ok && !wasP3Ok) {
                        runOnUiThread { audioManager.playSensorOkSound(isLeft = true) }
                    }
                    if (p4Ok && !wasP4Ok) {
                        runOnUiThread { audioManager.playSensorOkSound(isLeft = false) }
                    }
                    wasP3Ok = p3Ok
                    wasP4Ok = p4Ok
                }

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
            } catch (t: Throwable) {
                runOnUiThread {
                    statusText = "Erreur traitement : ${t.message}"
                }
            }
        }

        // Pipeline BLE -> SignalProcessor + CSV + OSC brut
        bleManager = MelomindBleManager(this).apply {
            onEegSamplesReceived = { samples ->
                val now = System.currentTimeMillis()
                for (sample in samples) {
                    signalProcessor.addSample(sample.first, sample.second)
                    if (dataExporter.isRecordingCsv) {
                        dataExporter.writeCsvRow(
                            now,
                            sample.first,
                            sample.second,
                            latestAnalysis,
                            latestFeedback
                        )
                    }
                }
                val last = samples.last()
                if (dataExporter.isOscEnabled) {
                    dataExporter.sendOscFloats(
                        "/melomind/eeg",
                        floatArrayOf(last.first, last.second)
                    )
                }
                runOnUiThread {
                    lastP3 = last.first
                    lastP4 = last.second
                }
            }
        }

        setContent {
            MaterialTheme {
                Scaffold(
                    topBar = {
                        Column {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "Néo MeloMind Studio",
                                        style = MaterialTheme.typography.titleLarge
                                    )
                                    TextButton(
                                        onClick = {
                                            try { bleManager.stopEegStream() } catch (_: Throwable) { }
                                            try { bleManager.disconnect().enqueue() } catch (_: Throwable) { }
                                            audioManager.stopAndRelease()
                                            dataExporter.close()
                                            finishAffinity()
                                        }
                                    ) {
                                        Text(
                                            text = "Quitter",
                                            color = Color(0xFFC62828),
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            TabRow(selectedTabIndex = selectedTab) {
                                Tab(
                                    selected = selectedTab == 0,
                                    onClick = { selectedTab = 0 },
                                    text = { Text("Séance") }
                                )
                                Tab(
                                    selected = selectedTab == 1,
                                    onClick = { selectedTab = 1 },
                                    text = { Text("Bandes") }
                                )
                                Tab(
                                    selected = selectedTab == 2,
                                    onClick = { selectedTab = 2 },
                                    text = { Text("Export") }
                                )
                            }
                        }
                    }
                ) { padding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.bg_melomind),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.White.copy(alpha = 0.55f))
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            when (selectedTab) {
                                0 -> SessionTab()
                                1 -> BandsTab()
                                2 -> ExportTab()
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SessionTab() {
        Text(statusText, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)

        if (!isConnected) {
            Button(onClick = { askBluetoothPermissionsAndScan() }, modifier = Modifier.fillMaxWidth()) {
                Text("Scanner le casque Melomind")
            }
            foundDevice?.let { device ->
                val deviceName = try {
                    device.name ?: device.address
                } catch (_: SecurityException) {
                    device.address
                }
                Button(onClick = { connectTo(device) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Connecter : $deviceName")
                }
            }
        } else {
            // 1. Contrôle qualité P3 / P4
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    QualityBadge("Électrode P3", latestAnalysis?.p3Quality ?: 0f)
                    QualityBadge("Électrode P4", latestAnalysis?.p4Quality ?: 0f)
                }
            }

            // Boutons Démarrer / Arrêter le flux EEG + Calibration sonore 30s
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        if (!isStreaming) {
                            wasP3Ok = false
                            wasP4Ok = false
                            signalProcessor.reset()
                            neurofeedbackEngine.reset()
                            bleManager.startEegStream()
                            audioManager.start()
                            isAudioPlaying = audioManager.isPlaying
                            isStreaming = true
                            statusText = "Streaming EEG actif (250 Hz)"
                        } else {
                            bleManager.stopEegStream()
                            audioManager.stopCalibrationAudioSequence()
                            audioManager.pause()
                            isAudioPlaying = false
                            isStreaming = false
                            statusText = "En pause"
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isStreaming) "Arrêter EEG" else "Démarrer EEG")
                }

                OutlinedButton(
                    onClick = {
                        if (isStreaming) {
                            calibrationResult = null
                            audioManager.startCalibrationAudioSequence()
                            neurofeedbackEngine.startCalibration(30)
                            statusText = "Calibration en cours (fermez les yeux)"
                        }
                    },
                    enabled = isStreaming && latestFeedback?.isCalibrating != true
                ) {
                    Text("Calibrer 30s")
                }
            }

            // Statut artefact / calibration
            val fb = latestFeedback
            if (fb?.isCalibrating == true) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFE3F2FD))
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Calibration sonore en cours : ${(fb.calibrationProgress * 100).toInt()} %",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Fermez les yeux. Un double signal sonore retentira à la fin.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        LinearProgressIndicator(
                            progress = { fb.calibrationProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            } else if (latestAnalysis?.isArtifact == true) {
                Text(
                    "⚠ Artefact détecté (mouvement / clignement) — récompense en pause",
                    color = Color(0xFFD32F2F),
                    fontWeight = FontWeight.Bold
                )
            }

            // Résultat de la dernière calibration
            calibrationResult?.let { res ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9))
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "Résultat de la calibration (${res.band.name} • ${res.totalDurationSeconds}s)",
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1B5E20)
                        )
                        Text("Seuil retenu (cible 75 %) : %.3f".format(res.threshold))
                        Text(
                            "Moyenne : %.3f  |  Min : %.3f  |  Max : %.3f".format(res.average, res.min, res.max),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Échantillons valides (hors artefacts) : ${res.validSamples}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Jauge de relaxation
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val scorePct = ((fb?.score ?: 0f) * 100).toInt()
                    val successPct = ((fb?.successRate ?: 0f) * 100).toInt()
                    Text(
                        "Score ${targetBand.name} : $scorePct % (Réussite : $successPct %)",
                        fontWeight = FontWeight.Bold
                    )
                    LinearProgressIndicator(
                        progress = { fb?.score ?: 0f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(12.dp)
                    )
                    Text(
                        "Seuil actif : %.3f".format(fb?.currentThreshold ?: 0f),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            // Choix de la bande cible
            Text("Bande de fréquence cible", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TargetBand.entries.forEach { band ->
                    FilterChip(
                        selected = targetBand == band,
                        onClick = {
                            targetBand = band
                            neurofeedbackEngine.targetBand = band
                        },
                        label = { Text(band.name) }
                    )
                }
            }

            // Mode de seuil
            Text("Mode de seuil", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = thresholdMode == ThresholdMode.ADAPTIVE,
                    onClick = {
                        thresholdMode = ThresholdMode.ADAPTIVE
                        neurofeedbackEngine.thresholdMode = ThresholdMode.ADAPTIVE
                    },
                    label = { Text("Adaptatif (75 %)") }
                )
                FilterChip(
                    selected = thresholdMode == ThresholdMode.MANUAL,
                    onClick = {
                        thresholdMode = ThresholdMode.MANUAL
                        neurofeedbackEngine.thresholdMode = ThresholdMode.MANUAL
                    },
                    label = { Text("Manuel") }
                )
            }
            if (thresholdMode == ThresholdMode.MANUAL) {
                Slider(
                    value = manualThreshold,
                    onValueChange = {
                        manualThreshold = it
                        neurofeedbackEngine.manualThreshold = it
                    },
                    valueRange = 0.05f..0.8f
                )
            }

            HorizontalDivider()

            // Sélection depuis Music/MeloMind/Sound_universe/
            Text("Univers sonores (Music/MeloMind/Sound_universe)", fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = { universeDropdownExpanded = true },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = universeTracks.isNotEmpty()
                    ) {
                        Text(
                            if (universeTracks.isEmpty()) "Aucun univers trouvé"
                            else "Choisir un univers (${universeTracks.size})"
                        )
                    }
                    DropdownMenu(
                        expanded = universeDropdownExpanded,
                        onDismissRequest = { universeDropdownExpanded = false }
                    ) {
                        universeTracks.forEach { track ->
                            DropdownMenuItem(
                                text = { Text(track.displayName) },
                                onClick = {
                                    universeDropdownExpanded = false
                                    audioManager.setAudioFile(track.file)
                                    audioFileName = track.displayName
                                    if (isStreaming) {
                                        audioManager.start()
                                        isAudioPlaying = audioManager.isPlaying
                                    }
                                }
                            )
                        }
                    }
                }
                OutlinedButton(onClick = { askAudioPermissionAndRefresh() }) {
                    Text("Actualiser")
                }
            }

            // Ou sélection manuelle d'un MP3 / WAV local
            OutlinedButton(
                onClick = { pickAudioLauncher.launch("audio/*") },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Ou parcourir un autre MP3 / WAV")
            }
            Text("Audio : $audioFileName", style = MaterialTheme.typography.bodySmall)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        audioManager.start()
                        isAudioPlaying = audioManager.isPlaying
                    },
                    enabled = audioManager.selectedUri != null,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Lire")
                }
                OutlinedButton(
                    onClick = {
                        audioManager.pause()
                        isAudioPlaying = false
                    },
                    enabled = isAudioPlaying,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Pause")
                }
                OutlinedButton(
                    onClick = {
                        audioManager.stop()
                        isAudioPlaying = false
                    },
                    enabled = audioManager.selectedUri != null,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Arrêt")
                }
            }
        }
    }

    @Composable
    private fun BandsTab() {
        Text("Tensions brutes", style = MaterialTheme.typography.titleMedium)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("P3 : %.2f µV".format(lastP3), style = MaterialTheme.typography.titleLarge)
            Text("P4 : %.2f µV".format(lastP4), style = MaterialTheme.typography.titleLarge)
        }
        HorizontalDivider()
        Text("Puissances relatives des bandes", style = MaterialTheme.typography.titleMedium)
        val bp = latestAnalysis?.bandPowers
        val total = bp?.total?.coerceAtLeast(1e-6f) ?: 1f
        BandBar("Delta (1–4 Hz)", (bp?.delta ?: 0f) / total, Color(0xFF5C6BC0))
        BandBar("Thêta (4–8 Hz)", (bp?.theta ?: 0f) / total, Color(0xFF26A69A))
        BandBar("Alpha (8–12 Hz)", (bp?.alpha ?: 0f) / total, Color(0xFF66BB6A))
        BandBar("SMR (12–15 Hz)", (bp?.smr ?: 0f) / total, Color(0xFFFFA726))
        BandBar("Bêta (15–30 Hz)", (bp?.beta ?: 0f) / total, Color(0xFFEF5350))
    }

    @Composable
    private fun ExportTab() {
        Text("Enregistrement CSV local", style = MaterialTheme.typography.titleMedium)
        Button(
            onClick = {
                if (!isRecordingCsv) {
                    val file = dataExporter.startCsvRecording()
                    lastCsvPath = file.absolutePath
                    isRecordingCsv = true
                } else {
                    dataExporter.stopCsvRecording()
                    isRecordingCsv = false
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (isRecordingCsv) "Arrêter l'enregistrement CSV"
                else "Démarrer l'enregistrement CSV"
            )
        }
        if (lastCsvPath.isNotEmpty()) {
            Text("Fichier : $lastCsvPath", style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        Text("Streaming OSC (Wi-Fi UDP vers PC)", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = oscHost,
            onValueChange = { oscHost = it; dataExporter.oscHost = it },
            label = { Text("Adresse IP du PC") },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = oscPort,
            onValueChange = {
                oscPort = it
                dataExporter.oscPort = it.toIntOrNull() ?: 4545
            },
            label = { Text("Port UDP (ex: 4545)") },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Switch(
                checked = oscEnabled,
                onCheckedChange = {
                    oscEnabled = it
                    dataExporter.oscHost = oscHost
                    dataExporter.oscPort = oscPort.toIntOrNull() ?: 4545
                    dataExporter.isOscEnabled = it
                }
            )
            Text(if (oscEnabled) "OSC actif (/melomind/eeg, /bands, /score)" else "OSC désactivé")
        }
    }

    @Composable
    private fun QualityBadge(label: String, quality: Float) {
        val color = when {
            quality >= 0.7f -> Color(0xFF2E7D32)
            quality >= 0.4f -> Color(0xFFF57C00)
            else -> Color(0xFFC62828)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .background(color, CircleShape)
            )
            Text("$label (${(quality * 100).toInt()}%)")
        }
    }

    @Composable
    private fun BandBar(label: String, ratio: Float, color: Color) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(label)
                Text("${(ratio * 100).toInt()} %")
            }
            LinearProgressIndicator(
                progress = { ratio.coerceIn(0f, 1f) },
                color = color,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
            )
        }
    }

    private fun refreshUniverseTracks() {
        universeTracks = audioManager.listSoundUniverseTracks()
    }

    private fun askAudioPermissionAndRefresh() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        requestAudioPermission.launch(perm)
    }

    private fun askBluetoothPermissionsAndScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        requestBluetoothPermissions.launch(perms)
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        statusText = "Recherche du casque Melomind..."
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(MelomindBleManager.SERVICE_MEASUREMENT))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        bluetoothAdapter?.bluetoothLeScanner?.startScan(
            listOf(filter),
            settings,
            object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    foundDevice = result.device
                    statusText = "Casque détecté !"
                    audioManager.playDeviceDetectedSound()
                    bluetoothAdapter?.bluetoothLeScanner?.stopScan(this)
                }
            }
        )
    }

    private fun connectTo(device: BluetoothDevice) {
        statusText = "Connexion en cours..."
        bleManager.connect(device)
            .retry(3, 100)
            .done {
                runOnUiThread {
                    isConnected = true
                    statusText = "Connecté !"
                    audioManager.playConnectionVoice()
                }
            }
            .fail { _, status ->
                runOnUiThread {
                    statusText = "Échec connexion (code $status)"
                }
            }
            .enqueue()
    }

    override fun onDestroy() {
        super.onDestroy()
        bleManager.disconnect().enqueue()
        audioManager.stopAndRelease()
        dataExporter.close()
    }
}
