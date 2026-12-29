package com.tonapp.melomind

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import no.nordicsemi.android.ble.BleManager
import java.util.UUID

class MelomindBleManager(context: Context) : BleManager(context) {

    companion object {
        val SERVICE_MEASUREMENT: UUID = UUID.fromString("0000b2a0-0000-1000-8000-00805f9b34fb")
        val CHAR_EEG_ACQUISITION: UUID = UUID.fromString("0000b2a5-0000-1000-8000-00805f9b34fb")
        val CHAR_BATTERY_LEVEL: UUID = UUID.fromString("0000b2a2-0000-1000-8000-00805f9b34fb")
        val CHAR_MAIL_BOX: UUID = UUID.fromString("0000b2a4-0000-1000-8000-00805f9b34fb")

        private const val HEADER_ALLOC = 2 // 2 octets d'index en BLE
        private const val NUM_CHANNELS = 2
        private const val BLE_VOLTAGE_FACTOR = (0.286e-6f / 8f)
    }

    private var eegChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null

    /** Callback appelée à chaque trame reçue : liste de paires (P3, P4) en microvolts (µV) */
    var onEegSamplesReceived: ((List<Pair<Float, Float>>) -> Unit)? = null

    override fun getGattCallback(): BleManagerGattCallback = MelomindGattCallback()

    private inner class MelomindGattCallback : BleManagerGattCallback() {
        override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
            val service = gatt.getService(SERVICE_MEASUREMENT) ?: return false
            eegChar = service.getCharacteristic(CHAR_EEG_ACQUISITION)
            batteryChar = service.getCharacteristic(CHAR_BATTERY_LEVEL)
            return eegChar != null
        }

        override fun initialize() {
            // Lecture batterie pour forcer l'appairage si nécessaire
            if (bluetoothDevice?.bondState != BluetoothDevice.BOND_BONDED) {
                batteryChar?.let { readCharacteristic(it).enqueue() }
            }

            requestMtu(47).enqueue()

            // Écoute des notifications EEG
            eegChar?.let { characteristic ->
                setNotificationCallback(characteristic).with { _, data ->
                    val bytes = data.value ?: return@with
                    val samples = decodeEegFrame(bytes)
                    if (samples.isNotEmpty()) {
                        onEegSamplesReceived?.invoke(samples)
                    }
                }
            }
        }

        override fun onServicesInvalidated() {
            eegChar = null
            batteryChar = null
        }
    }

    fun startEegStream() {
        eegChar?.let { enableNotifications(it).enqueue() }
    }

    fun stopEegStream() {
        eegChar?.let { disableNotifications(it).enqueue() }
    }

    private fun decodeEegFrame(frame: ByteArray): List<Pair<Float, Float>> {
        if ((frame.size - HEADER_ALLOC) % (NUM_CHANNELS * 2) != 0) return emptyList()

        val numSamples = (frame.size - HEADER_ALLOC) / (NUM_CHANNELS * 2)
        val result = ArrayList<Pair<Float, Float>>(numSamples)

        for (pos in 0 until numSamples) {
            val offset = HEADER_ALLOC + pos * 4
            val p3MicroVolts = decodeSampleToMicroVolts(frame[offset], frame[offset + 1])
            val p4MicroVolts = decodeSampleToMicroVolts(frame[offset + 2], frame[offset + 3])
            result.add(Pair(p3MicroVolts, p4MicroVolts))
        }
        return result
    }

    private fun decodeSampleToMicroVolts(b0: Byte, b1: Byte): Float {
        var raw = ((b0.toInt() and 0xFF) shl 12) or ((b1.toInt() and 0xFF) shl 4)
        raw = if ((raw and 0x80000) > 0) {
            raw or -1048576
        } else {
            raw and 1048575
        }
        // Conversion en µV (Volts * 1_000_000)
        return raw * BLE_VOLTAGE_FACTOR * 1_000_000f
    }
}
