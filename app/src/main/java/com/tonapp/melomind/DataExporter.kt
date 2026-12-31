package com.tonapp.melomind

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DataExporter(private val context: Context) {

    // --- Export CSV ---
    private var csvWriter: FileWriter? = null
    var currentCsvFile: File? = null
        private set
    val isRecordingCsv: Boolean get() = csvWriter != null

    fun startCsvRecording(): File {
        stopCsvRecording()
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val file = File(dir, "melomind_$timestamp.csv")
        csvWriter = FileWriter(file, false).apply {
            appendLine("timestamp_ms,p3_uv,p4_uv,artifact,delta,theta,alpha,smr,beta,score,threshold")
        }
        currentCsvFile = file
        return file
    }

    fun writeCsvRow(
        timestampMs: Long,
        p3Uv: Float,
        p4Uv: Float,
        analysis: EegAnalysisResult?,
        feedback: FeedbackState?
    ) {
        val w = csvWriter ?: return
        try {
            val bp = analysis?.bandPowers
            val line = String.format(
                Locale.US,
                "%d,%.3f,%.3f,%d,%.5f,%.5f,%.5f,%.5f,%.5f,%.4f,%.4f\n",
                timestampMs,
                p3Uv,
                p4Uv,
                if (analysis?.isArtifact == true) 1 else 0,
                bp?.delta ?: 0f,
                bp?.theta ?: 0f,
                bp?.alpha ?: 0f,
                bp?.smr ?: 0f,
                bp?.beta ?: 0f,
                feedback?.score ?: 0f,
                feedback?.currentThreshold ?: 0f
            )
            w.write(line)
        } catch (_: Exception) {
        }
    }

    fun stopCsvRecording() {
        try {
            csvWriter?.flush()
            csvWriter?.close()
        } catch (_: Exception) {
        } finally {
            csvWriter = null
        }
    }

    // --- Streaming OSC (UDP Wi-Fi vers PC / Neuromore / OpenViBE) ---
    var isOscEnabled: Boolean = false
    var oscHost: String = "192.168.1.10"
    var oscPort: Int = 4545

    private val oscScope = CoroutineScope(Dispatchers.IO)
    private var udpSocket: DatagramSocket? = null

    fun sendOscFloats(address: String, values: FloatArray) {
        if (!isOscEnabled || oscHost.isBlank()) return
        oscScope.launch {
            try {
                if (udpSocket == null || udpSocket?.isClosed == true) {
                    udpSocket = DatagramSocket()
                }
                val packetBytes = buildOscMessage(address, values)
                val inetAddr = InetAddress.getByName(oscHost.trim())
                val packet = DatagramPacket(packetBytes, packetBytes.size, inetAddr, oscPort)
                udpSocket?.send(packet)
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        stopCsvRecording()
        udpSocket?.close()
        udpSocket = null
    }

    /** Encode un message OSC standard minimal (adresse + type tag ",fff..." + floats Big-Endian) */
    private fun buildOscMessage(address: String, values: FloatArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeOscString(out, address)
        writeOscString(out, "," + "f".repeat(values.size))
        val buf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        for (v in values) {
            buf.clear()
            buf.putFloat(v)
            out.write(buf.array())
        }
        return out.toByteArray()
    }

    private fun writeOscString(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.write(bytes)
        out.write(0) // Terminaison nulle
        val padding = (4 - ((bytes.size + 1) % 4)) % 4
        repeat(padding) { out.write(0) }
    }
}
