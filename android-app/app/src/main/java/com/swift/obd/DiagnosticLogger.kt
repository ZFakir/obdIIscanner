package com.swift.obd

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DatalogFileInfo(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isActive: Boolean
)

data class DatalogStatus(
    val enabled: Boolean = true,
    val activeFileName: String? = null,
    val activeRows: Int = 0,
    val files: List<DatalogFileInfo> = emptyList()
)

/**
 * Asynchronous, zero-blocking diagnostic CSV datalogger.
 * Captures raw ELM327/KWP2000 frames, all 21 00 payload bytes, round-trip latency,
 * unfiltered vs displayed RPM, temps, fuel, glitches, and connection events without
 * ever stalling the Bluetooth polling loop.
 */
class DiagnosticLogger(context: Context) {
    companion object {
        private const val MAX_LOG_FILES = 25
        private const val CSV_HEADER =
            "ts_ms,elapsed_s,event,cmd,rtt_ms,hz,raw_rpm,rpm_unfiltered,rpm_displayed," +
                "coolant_c,engine_temp_c,tps_pct,speed_kmh,fuel_ml_s,trip_fuel_ml," +
                "voltage,dtc_count,kwp_hex,raw_lines"
    }

    val logDir: File = File(context.filesDir, "datalogs").apply { mkdirs() }

    private val queue = LinkedBlockingQueue<String>(4096)
    private val running = AtomicBoolean(true)
    private val enabledFlag = AtomicBoolean(true)
    private val rowCounter = AtomicInteger(0)

    @Volatile
    private var currentFile: File? = null

    @Volatile
    private var sessionStartMs: Long = 0L

    private var writer: BufferedWriter? = null
    private val fileLock = Any()

    private val _status = MutableStateFlow(DatalogStatus())
    val status: StateFlow<DatalogStatus> = _status.asStateFlow()

    private val writerThread = Thread({
        var unflushed = 0
        var lastFlushMs = System.currentTimeMillis()
        while (running.get() || queue.isNotEmpty()) {
            try {
                val line = queue.poll(250L, TimeUnit.MILLISECONDS)
                if (line != null) {
                    synchronized(fileLock) {
                        val w = writer
                        if (w != null) {
                            w.write(line)
                            w.newLine()
                            unflushed++
                        }
                    }
                }
                val now = System.currentTimeMillis()
                if (unflushed >= 20 || (unflushed > 0 && now - lastFlushMs >= 1000L)) {
                    synchronized(fileLock) {
                        try {
                            writer?.flush()
                        } catch (_: Exception) {
                        }
                    }
                    unflushed = 0
                    lastFlushMs = now
                    refreshStatus()
                }
            } catch (_: Exception) {
            }
        }
        synchronized(fileLock) {
            try {
                writer?.flush()
                writer?.close()
            } catch (_: Exception) {
            }
            writer = null
        }
    }, "ObdDiagLogger").apply {
        isDaemon = true
        start()
    }

    init {
        refreshStatus()
    }

    fun setEnabled(enabled: Boolean) {
        enabledFlag.set(enabled)
        if (!enabled) {
            closeCurrentFile()
        }
        refreshStatus()
    }

    fun startNewSession(
        deviceName: String,
        protocol: String,
        vin: String,
        ecuSw: String,
        calibration: RpmCalibration
    ) {
        if (!enabledFlag.get()) return
        closeCurrentFile()
        pruneOldFiles()

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(logDir, "swift_obd_$stamp.csv")
        sessionStartMs = System.currentTimeMillis()
        rowCounter.set(0)

        synchronized(fileLock) {
            try {
                val w = BufferedWriter(FileWriter(file, false), 16 * 1024)
                w.write("# app=SwiftOBD_Citroen")
                w.newLine()
                w.write("# started_iso=${SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date(sessionStartMs))}")
                w.newLine()
                w.write("# device=${sanitize(deviceName)} protocol=${sanitize(protocol)} vin=${sanitize(vin)} ecu=${sanitize(ecuSw)}")
                w.newLine()
                w.write(
                    "# cal rpm_idx=${calibration.byteIndex} rpm_w=${calibration.widthBytes} rpm_scale=${calibration.scale} " +
                        "tps_idx=${calibration.throttleByteIndex} tps_idle=${calibration.throttleIdleBaseline} " +
                        "ect_idx=${calibration.coolantByteIndex} eng_idx=${calibration.engineTempByteIndex} bosch_temp=${calibration.tempUseBoschScale}"
                )
                w.newLine()
                w.write(CSV_HEADER)
                w.newLine()
                w.flush()
                writer = w
                currentFile = file
            } catch (_: Exception) {
                writer = null
                currentFile = null
            }
        }
        refreshStatus()
    }

    fun logEvent(event: String, cmd: String = "", rttMs: Int = 0, rawLines: List<String> = emptyList(), note: String = "") {
        if (!enabledFlag.get()) return
        ensureFileOpenIfNeeded()
        val now = System.currentTimeMillis()
        val elapsed = if (sessionStartMs > 0L) (now - sessionStartMs) / 1000.0 else 0.0
        val rawJoined = buildString {
            if (note.isNotEmpty()) append(note)
            if (rawLines.isNotEmpty()) {
                if (isNotEmpty()) append(" | ")
                append(rawLines.joinToString(" / "))
            }
        }
        val row = "$now,${"%.3f".format(Locale.US, elapsed)},${csv(event)},${csv(cmd)},$rttMs,,,,,,,,,,,,,," +
            csv(rawJoined)
        enqueueRow(row)
    }

    fun logSample(
        event: String,
        cmd: String,
        rttMs: Int,
        hz: Double,
        rawRpm: Int?,
        rpmUnfiltered: Int,
        rpmDisplayed: Int,
        coolantC: Int?,
        engineTempC: Int?,
        tpsPct: Double?,
        speedKmh: Double,
        fuelMlPerSec: Double?,
        tripFuelMl: Double,
        voltage: Double?,
        dtcCount: Int?,
        kwpBytes: List<Int>,
        rawLines: List<String> = emptyList()
    ) {
        if (!enabledFlag.get()) return
        ensureFileOpenIfNeeded()
        val now = System.currentTimeMillis()
        val elapsed = if (sessionStartMs > 0L) (now - sessionStartMs) / 1000.0 else 0.0
        val kwpHex = if (kwpBytes.isEmpty()) "" else kwpBytes.joinToString(" ") { "%02X".format(it) }
        val rawJoined = if (rawLines.isEmpty()) "" else rawLines.joinToString(" / ")

        val row = buildString(192) {
            append(now).append(',')
            append("%.3f".format(Locale.US, elapsed)).append(',')
            append(csv(event)).append(',')
            append(csv(cmd)).append(',')
            append(rttMs).append(',')
            append("%.2f".format(Locale.US, hz)).append(',')
            append(rawRpm?.toString() ?: "").append(',')
            append(rpmUnfiltered).append(',')
            append(rpmDisplayed).append(',')
            append(coolantC?.toString() ?: "").append(',')
            append(engineTempC?.toString() ?: "").append(',')
            append(tpsPct?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            append("%.1f".format(Locale.US, speedKmh)).append(',')
            append(fuelMlPerSec?.let { "%.3f".format(Locale.US, it) } ?: "").append(',')
            append("%.2f".format(Locale.US, tripFuelMl)).append(',')
            append(voltage?.let { "%.2f".format(Locale.US, it) } ?: "").append(',')
            append(dtcCount?.toString() ?: "").append(',')
            append(csv(kwpHex)).append(',')
            append(csv(rawJoined))
        }
        enqueueRow(row)
    }

    fun flushNow() {
        // Drain briefly then flush so sharing an active log includes the very latest rows
        var spins = 0
        while (queue.isNotEmpty() && spins < 20) {
            Thread.sleep(10L)
            spins++
        }
        synchronized(fileLock) {
            try {
                writer?.flush()
            } catch (_: Exception) {
            }
        }
        refreshStatus()
    }

    fun closeCurrentFile() {
        flushNow()
        synchronized(fileLock) {
            try {
                writer?.flush()
                writer?.close()
            } catch (_: Exception) {
            }
            writer = null
            currentFile = null
        }
        refreshStatus()
    }

    fun deleteFile(file: File) {
        if (file == currentFile) {
            closeCurrentFile()
        }
        try {
            file.delete()
        } catch (_: Exception) {
        }
        refreshStatus()
    }

    fun shutdown() {
        running.set(false)
        closeCurrentFile()
    }

    private fun ensureFileOpenIfNeeded() {
        if (currentFile == null && enabledFlag.get()) {
            startNewSession("OBDII", "Connecting", "", "", RpmCalibration())
        }
    }

    private fun enqueueRow(row: String) {
        if (queue.offer(row)) {
            rowCounter.incrementAndGet()
        }
    }

    private fun pruneOldFiles() {
        val all = logDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (all.size >= MAX_LOG_FILES) {
            all.drop(MAX_LOG_FILES - 1).forEach {
                if (it != currentFile) {
                    try {
                        it.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    fun refreshStatus() {
        val active = currentFile
        val files = logDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?.map {
                DatalogFileInfo(
                    file = it,
                    name = it.name,
                    sizeBytes = it.length(),
                    lastModifiedMs = it.lastModified(),
                    isActive = (active != null && it.absolutePath == active.absolutePath)
                )
            } ?: emptyList()

        _status.value = DatalogStatus(
            enabled = enabledFlag.get(),
            activeFileName = active?.name,
            activeRows = rowCounter.get(),
            files = files
        )
    }

    private fun sanitize(s: String): String = s.replace('\n', ' ').replace('\r', ' ').trim()

    private fun csv(s: String): String {
        val clean = sanitize(s)
        return if (clean.contains(',') || clean.contains('"')) {
            "\"${clean.replace("\"", "\"\"")}\""
        } else clean
    }
}
