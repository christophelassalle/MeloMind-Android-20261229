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
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {

    private lateinit var bleManager: MelomindBleManager
    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private var statusText by mutableStateOf("Prêt à scanner")
    private var foundDevice by mutableStateOf<BluetoothDevice?>(null)
    private var isConnected by mutableStateOf(false)
    private var isStreaming by mutableStateOf(false)
    private var lastP3 by mutableStateOf(0f)
    private var lastP4 by mutableStateOf(0f)

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startScan() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bleManager = MelomindBleManager(this).apply {
            onEegSamplesReceived = { samples ->
                val last = samples.last()
                lastP3 = last.first
                lastP4 = last.second
            }
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)
                    ) {
                        Text("Melomind Local", style = MaterialTheme.typography.headlineMedium)
                        Text(statusText)

                        if (!isConnected) {
                            Button(onClick = { askPermissionsAndScan() }) {
                                Text("Scanner le casque")
                            }
                            foundDevice?.let { device ->
                            Button(onClick = { connectTo(device) }) {
                                    val deviceName = try {
                                        device.name ?: device.address
                                    } catch (_: SecurityException) {
                                        device.address
                                    }
                                    Text("Connecter : $deviceName")
                                }
                            }
                        } else {
                            Text("P3 : %.2f µV".format(lastP3), style = MaterialTheme.typography.titleLarge)
                            Text("P4 : %.2f µV".format(lastP4), style = MaterialTheme.typography.titleLarge)

                            Button(onClick = {
                                if (!isStreaming) {
                                    bleManager.startEegStream()
                                    isStreaming = true
                                    statusText = "Streaming EEG actif (250 Hz)"
                                } else {
                                    bleManager.stopEegStream()
                                    isStreaming = false
                                    statusText = "Streaming en pause"
                                }
                            }) {
                                Text(if (isStreaming) "Arrêter EEG" else "Démarrer EEG")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun askPermissionsAndScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        requestPermissions.launch(perms)
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        statusText = "Recherche du service Melomind..."
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(MelomindBleManager.SERVICE_MEASUREMENT))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        bluetoothAdapter?.bluetoothLeScanner?.startScan(listOf(filter), settings, object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                foundDevice = result.device
                statusText = "Casque détecté : ${result.device.name ?: result.device.address}"
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(this)
            }
        })
    }

    private fun connectTo(device: BluetoothDevice) {
        statusText = "Connexion en cours..."
        bleManager.connect(device)
            .retry(3, 100)
            .done {
                runOnUiThread {
                    isConnected = true
                    statusText = "Connecté !"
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
    }
}
