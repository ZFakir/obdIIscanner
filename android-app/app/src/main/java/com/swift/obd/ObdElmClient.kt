package com.swift.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.locks.LockSupport
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Direct Android Classic Bluetooth SPP (RFCOMM) ELM327 OBD-II &
 * 2022 Suzuki Swift 1.2 (K12M / Bosch ME17.9.61) KWP2000-over-CAN engine
 * with periodic auto-reconnect, glitch-free RPM/temp filtering, and trip logging.
 */
class ObdElmClient(
    private val scope: CoroutineScope,
    private val gpsTracker: GpsSpeedTracker,
    private val tripHistory: TripHistoryRepository,
    private val diagLogger: DiagnosticLogger,
    private val fuelPriceProvider: () -> Double,
    initialCalibration: RpmCalibration
) {
    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val RECONNECT_DELAY_MS = 3500L
        private const val SILENCE_TIMEOUT_MS = 4000L
    }

    private val _state = MutableStateFlow(TelemetryState(calibration = initialCalibration))
    val state: StateFlow<TelemetryState> = _state.asStateFlow()

    @Volatile
    private var calibration: RpmCalibration = initialCalibration

    @Volatile
    private var autoReconnectEnabled: Boolean = false

    @Volatile
    private var preferKwpFirst: Boolean = true // 2022 Swift 1.2 K12M default; skips 4.5s 0100 timeout on reconnect

    @Volatile
    private var pendingBlockScan: Boolean = false

    fun requestEcuBlockScan(): Boolean {
        val st = _state.value.connectionState
        if (st != ConnectionState.LIVE_KWP2000) return false
        pendingBlockScan = true
        return true
    }

    private var targetAdapter: BluetoothAdapter? = null
    private var targetDevice: BluetoothDevice? = null

    private var workerJob: Job? = null
    private var activeSocket: BluetoothSocket? = null

    private var peakRpm = 0
    private var minRpm = Int.MAX_VALUE
    private var tripFuelLiters = 0.0
    private var tripDistanceFallbackKm = 0.0
    private var tripDurationSec = 0L
    private var tripIdleSec = 0L
    private var lastSampleMs = 0L
    private val sampleWindowMs = ArrayDeque<Long>()

    // Glitch & thermal median filters
    private var lastValidRpm = 0
    private var consecutiveZeroRpmFrames = 0
    private val coolantWindow = ArrayDeque<Int>()
    private val engineTempWindow = ArrayDeque<Int>()
    private var lastElmCmdSent: String? = null

    fun updateCalibration(newCal: RpmCalibration) {
        calibration = newCal
        peakRpm = 0
        minRpm = Int.MAX_VALUE
        coolantWindow.clear()
        engineTempWindow.clear()
        _state.value = _state.value.copy(
            calibration = newCal,
            peakRpm = 0,
            minRpm = 0
        )
    }

    fun resetFuelUsed() {
        tripFuelLiters = 0.0
        tripHistory.resetActiveFuelCounter()
        _state.value = _state.value.copy(
            tripFuelLiters = 0.0,
            tripAvgL100km = null,
            tripAvgKmPerL = null
        )
    }

    fun resetTripAndPeaks(saveCurrentToHistory: Boolean = true) {
        if (saveCurrentToHistory) {
            tripHistory.finalizeActiveTripIfMeaningful()
        }
        peakRpm = 0
        minRpm = Int.MAX_VALUE
        tripFuelLiters = 0.0
        tripDistanceFallbackKm = 0.0
        tripDurationSec = 0L
        tripIdleSec = 0L
        gpsTracker.resetTripDistance()
        _state.value = _state.value.copy(
            peakRpm = 0,
            minRpm = 0,
            tripDistanceKm = 0.0,
            tripFuelLiters = 0.0,
            tripDurationSec = 0L,
            tripIdleSec = 0L,
            tripAvgL100km = null,
            tripAvgKmPerL = null
        )
    }

    fun disconnect(userInitiated: Boolean = true) {
        if (userInitiated) {
            autoReconnectEnabled = false
        }
        workerJob?.cancel()
        workerJob = null
        closeSocketQuietly()
        diagLogger.logEvent("DISCONNECT", note = if (userInitiated) "user" else "lifecycle")
        diagLogger.closeCurrentFile()
        tripHistory.finalizeActiveTripIfMeaningful()
        lastValidRpm = 0
        consecutiveZeroRpmFrames = 0
        _state.value = _state.value.copy(
            connectionState = ConnectionState.DISCONNECTED,
            statusMessage = if (userInitiated) "Disconnected" else "Standby",
            rpm = 0,
            sampleHz = 0.0,
            latencyMs = 0
        )
    }

    /**
     * Called on activity resume so if Bluetooth was re-enabled or the car was turned back on,
     * periodic reconnection resumes immediately without needing an app restart.
     */
    @SuppressLint("MissingPermission")
    fun ensureReconnectingIfTargetSet() {
        val adapter = targetAdapter ?: return
        val device = targetDevice ?: return
        if (autoReconnectEnabled && (workerJob == null || workerJob?.isActive != true)) {
            connectBluetooth(adapter, device)
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBluetooth(adapter: BluetoothAdapter, device: BluetoothDevice) {
        workerJob?.cancel()
        workerJob = null
        closeSocketQuietly()

        targetAdapter = adapter
        targetDevice = device
        autoReconnectEnabled = true
        val devName = device.name ?: device.address

        workerJob = scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (isActive && autoReconnectEnabled) {
                attempt++
                if (!adapter.isEnabled) {
                    _state.value = _state.value.copy(
                        connectionState = ConnectionState.RECONNECTING,
                        statusMessage = "Bluetooth off — waiting...",
                        deviceName = devName,
                        rpm = 0,
                        sampleHz = 0.0
                    )
                    delay(RECONNECT_DELAY_MS)
                    continue
                }

                _state.value = _state.value.copy(
                    connectionState = if (attempt == 1) ConnectionState.CONNECTING else ConnectionState.RECONNECTING,
                    statusMessage = if (attempt == 1) "Connecting to $devName..." else "Auto-reconnecting $devName (#$attempt)...",
                    deviceName = devName,
                    sampleHz = 0.0
                )

                var hadLiveSession = false
                try {
                    try {
                        adapter.cancelDiscovery()
                    } catch (_: Exception) {
                    }

                    val socket = openRfcommSocket(device)
                    activeSocket = socket
                    val input = socket.inputStream
                    val output = socket.outputStream
                    lastElmCmdSent = null
                    lastValidRpm = 0
                    consecutiveZeroRpmFrames = 0
                    coolantWindow.clear()
                    engineTempWindow.clear()

                    _state.value = _state.value.copy(statusMessage = "Init ELM327...")
                    delay(180L)

                    val atz = sendCommand(input, output, "ATZ", 2500L)
                    if (!atz.uppercase().contains("ELM") &&
                        !atz.uppercase().contains("OBD") &&
                        !atz.uppercase().contains("STN") &&
                        !atz.uppercase().contains("OK")
                    ) {
                        throw IOException("ELM327 init failed")
                    }

                    sendCommand(input, output, "ATE0", 700L)
                    sendCommand(input, output, "ATL0", 700L)
                    sendCommand(input, output, "ATS0", 700L)
                    sendCommand(input, output, "ATAL", 700L)
                    sendCommand(input, output, "ATAT2", 700L)
                    val voltage = parseVoltage(sendCommand(input, output, "ATRV", 900L))

                    // Fast protocol selection: try preferred protocol first to avoid 4.5s reconnect stall
                    var started = false
                    if (preferKwpFirst) {
                        _state.value = _state.value.copy(statusMessage = "Syncing Suzuki KWP2000-CAN...")
                        if (trySetupSuzukiKwp(input, output)) {
                            hadLiveSession = true
                            started = true
                            attempt = 0
                            streamSuzukiKwp2000(input, output, devName, voltage)
                        }
                    }

                    if (!started) {
                        _state.value = _state.value.copy(statusMessage = "Probing OBD-II Mode 01...")
                        sendCommand(input, output, "ATH0", 700L)
                        sendCommand(input, output, "ATSP0", 700L)
                        val pid00 = sendCommand(input, output, "0100", 4000L)
                        if (pid00.replace(" ", "").uppercase().contains("4100")) {
                            preferKwpFirst = false
                            hadLiveSession = true
                            attempt = 0
                            streamStandardObd(input, output, devName, voltage)
                        } else if (!preferKwpFirst && trySetupSuzukiKwp(input, output)) {
                            preferKwpFirst = true
                            hadLiveSession = true
                            attempt = 0
                            streamSuzukiKwp2000(input, output, devName, voltage)
                        } else {
                            val vStr = voltage?.let { "%.1fV".format(it) } ?: "--V"
                            throw IOException("ECU asleep ($vStr) — waiting for ignition")
                        }
                    }
                } catch (e: Exception) {
                    if (hadLiveSession) {
                        // Car switched off or scanner powered down -> save completed drive cleanly
                        diagLogger.logEvent("SESSION_END", note = e.message ?: "Link lost")
                        diagLogger.closeCurrentFile()
                        tripHistory.finalizeActiveTripIfMeaningful()
                        tripFuelLiters = 0.0
                        tripDistanceFallbackKm = 0.0
                        tripDurationSec = 0L
                        tripIdleSec = 0L
                        peakRpm = 0
                        minRpm = Int.MAX_VALUE
                        gpsTracker.resetTripDistance()
                    }
                    if (isActive && autoReconnectEnabled) {
                        _state.value = _state.value.copy(
                            connectionState = ConnectionState.RECONNECTING,
                            statusMessage = "${e.message ?: "Link lost"} · retrying...",
                            rpm = 0,
                            sampleHz = 0.0,
                            latencyMs = 0
                        )
                    }
                } finally {
                    closeSocketQuietly()
                }

                if (isActive && autoReconnectEnabled) {
                    delay(RECONNECT_DELAY_MS)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        // 1. Insecure SPP (most reliable for cheap ELM327 v1.5 clones on Android 12-15)
        try {
            val insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            insecure.connect()
            return insecure
        } catch (_: Exception) {
        }
        // 2. Secure SPP
        try {
            val secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
            secure.connect()
            return secure
        } catch (_: Exception) {
        }
        // 3. Reflection RFCOMM channel 1 fallback for Android stacks that fail SDP after power cycle
        val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
        val fallback = m.invoke(device, 1) as BluetoothSocket
        fallback.connect()
        return fallback
    }

    private fun trySetupSuzukiKwp(input: InputStream, output: OutputStream): Boolean {
        sendCommand(input, output, "ATH1", 700L)
        sendCommand(input, output, "ATSP6", 700L)
        sendCommand(input, output, "ATCAF1", 700L)
        sendCommand(input, output, "ATSH7E0", 700L)
        sendCommand(input, output, "ATCRA7E8", 700L)
        sendCommand(input, output, "ATST28", 700L) // 160ms for handshake
        sendCommand(input, output, "ATAT2", 700L)

        val tp = parseIsoTpCan(sendLines(input, output, "3E", 1000L))
        if (tp != null && tp.isNotEmpty() && tp[0] == 0x7E) return true

        val vinBytes = parseIsoTpCan(sendLines(input, output, "1A90", 1400L))
        return vinBytes != null && vinBytes.size >= 2 && vinBytes[0] == 0x5A && vinBytes[1] == 0x90
    }

    private suspend fun streamSuzukiKwp2000(
        input: InputStream,
        output: OutputStream,
        devName: String,
        initialVoltage: Double?
    ) {
        val vinBytes = parseIsoTpCan(sendLines(input, output, "1A90", 1400L))
        val vin = if (vinBytes != null && vinBytes.size > 2 && vinBytes[0] == 0x5A && vinBytes[1] == 0x90) {
            vinBytes.drop(2).filter { it in 32..126 }.map { it.toChar() }.joinToString("").trim()
        } else ""

        delay(20L)
        val d0 = parseIsoTpCan(sendLines(input, output, "21D0", 1200L))
        val ecuSw = if (d0 != null && d0.size > 2 && d0[0] == 0x61 && d0[1] == 0xD0) {
            d0.drop(2).map { if (it in 32..126) it.toChar() else ' ' }
                .joinToString("").replace(Regex("\\s+"), " ").trim()
        } else "Suzuki Bosch ME17.9.61"

        delay(20L)
        val dtcBytes = parseIsoTpCan(sendLines(input, output, "1800FF00", 1200L))
        val dtcCount = if (dtcBytes != null && dtcBytes.size >= 2 && dtcBytes[0] == 0x58) {
            dtcBytes[1]
        } else null

        // Probe UDS single-frame DIDs (22 F4 0C = factory RPM, 22 F4 05 = factory Coolant Temp)
        // If Bosch ME17.9.61 supports these, latency drops 5x and temp/RPM are 100% factory exact!
        val udsRpmTest = parseIsoTpCan(sendLines(input, output, "22F40C", 700L))
        val supportsUdsRpm = udsRpmTest != null && udsRpmTest.size >= 5 &&
            udsRpmTest[0] == 0x62 && udsRpmTest[1] == 0xF4 && udsRpmTest[2] == 0x0C
        val udsEctTest = parseIsoTpCan(sendLines(input, output, "22F405", 700L))
        val supportsUdsEct = udsEctTest != null && udsEctTest.size >= 4 &&
            udsEctTest[0] == 0x62 && udsEctTest[1] == 0xF4 && udsEctTest[2] == 0x05

        // Start session CSV BEFORE probes so every diagnostic event lands inside this drive's CSV.
        diagLogger.startNewSession(
            deviceName = devName,
            protocol = if (supportsUdsRpm) "UDS-CAN 500k" else "KWP2000-CAN 500k",
            vin = vin,
            ecuSw = ecuSw,
            calibration = calibration
        )

        // Fast explicit OBD-II Mode 01 probe on CAN 500k (both 7DF functional & 7E0 physical).
        // If this ME17.9.61 answers 010C (RPM), promote straight to 20Hz factory OBD-II!
        if (!supportsUdsRpm) {
            for (hdr in listOf("7DF", "7E0")) {
                sendCommand(input, output, "ATSH$hdr", 400L)
                val obdRpmLines = sendLines(input, output, "010C", 500L)
                val obdRpmPayload = parseIsoTpCan(obdRpmLines)
                val obdEctLines = sendLines(input, output, "0105", 500L)
                diagLogger.logEvent(
                    event = "OBD_CAN_PROBE",
                    cmd = "$hdr:010C/0105",
                    rawLines = obdRpmLines + obdEctLines,
                    note = "rpmOk=${obdRpmPayload != null && obdRpmPayload.size >= 4 && obdRpmPayload[0] == 0x41 && obdRpmPayload[1] == 0x0C}"
                )
                if (obdRpmPayload != null && obdRpmPayload.size >= 4 &&
                    obdRpmPayload[0] == 0x41 && obdRpmPayload[1] == 0x0C
                ) {
                    diagLogger.logEvent("OBD_CAN_PROMOTE", cmd = "ATSH$hdr", note = "Using factory Mode 01 on CAN 500k")
                    sendCommand(input, output, "ATH0", 500L)
                    sendCommand(input, output, "ATCAF1", 500L)
                    preferKwpFirst = false
                    streamStandardObd(input, output, devName, initialVoltage)
                    return
                }
            }
            sendCommand(input, output, "ATSH7E0", 400L)
        }

        // Test manual ISO-TP chunked read (ATCAF0 + Flow Control BS=4, STmin=5ms):
        // Unlocks ALL 146 bytes of Suzuki 21 00 on 5-frame-limited ELM327 v1.5 clones AND
        // eliminates the 850ms alternating ISO-TP stall!
        var useCaf0Stream = false
        var caf0UseHint = true
        var probeLines: List<String> = emptyList()
        var baselineFrames = 0

        if (!supportsUdsRpm) {
            sendCommand(input, output, "ATCAF0", 500L)
            sendCommand(input, output, "ATST14", 500L)

            val t0 = System.currentTimeMillis()
            var (cafPayload1, cafLines1) = readIsoTpChunkedCaf0(input, output, "2100", useFrameHint = true)
            var dtCaf = (System.currentTimeMillis() - t0).toInt()
            if (cafPayload1 == null || cafPayload1.size < 36) {
                caf0UseHint = false
                val tRetry = System.currentTimeMillis()
                val retry = readIsoTpChunkedCaf0(input, output, "2100", useFrameHint = false)
                cafPayload1 = retry.first
                cafLines1 = retry.second
                dtCaf = (System.currentTimeMillis() - tRetry).toInt()
            }

            val fullHex = cafPayload1?.drop(2)?.joinToString(" ") { "%02X".format(it) } ?: ""
            diagLogger.logEvent(
                event = "CAF0_2100_PROBE",
                cmd = if (caf0UseHint) "CAF0_2100_HINT" else "CAF0_2100_RAW",
                rttMs = dtCaf,
                rawLines = if (cafPayload1 == null || cafPayload1.size < 36) cafLines1.take(8) else emptyList(),
                note = "len=${cafPayload1?.size ?: 0} hex=$fullHex"
            )

            if (cafPayload1 != null && cafPayload1.size >= 36 && cafPayload1[0] == 0x61 && cafPayload1[1] == 0x00) {
                val t2 = System.currentTimeMillis()
                val (cafPayload2, _) = readIsoTpChunkedCaf0(input, output, "2100", useFrameHint = caf0UseHint)
                val dt2 = (System.currentTimeMillis() - t2).toInt()
                if (cafPayload2 != null && cafPayload2.size >= 36 && cafPayload2[0] == 0x61 && cafPayload2[1] == 0x00) {
                    useCaf0Stream = true
                    probeLines = cafLines1.take(6)
                    diagLogger.logEvent(
                        event = "CAF0_STREAM_OK",
                        cmd = "CAF0_2100",
                        rttMs = dt2,
                        note = "p1=${cafPayload1.size}B p2=${cafPayload2.size}B hint=$caf0UseHint"
                    )
                } else {
                    diagLogger.logEvent(
                        event = "CAF0_STREAM_FALLBACK",
                        cmd = "CAF0_2100",
                        rttMs = dt2,
                        note = "p1=${cafPayload1.size}B p2=${cafPayload2?.size ?: 0}B"
                    )
                }
            }

            if (!useCaf0Stream) {
                sendCommand(input, output, "ATCAF1", 500L)
                sendCommand(input, output, "ATST28", 500L)
                probeLines = sendLines(input, output, "2100", 1400L)
                baselineFrames = countPositiveRxFrames(probeLines, "7E8")
            }
        }

        // Adaptive ATST tuning for 500kbps CAN (only used in ATCAF1 fallback mode)
        var atstLevel = 1 // 0=ATST0C(48ms), 1=ATST14(80ms), 2=ATST20(128ms), 3=ATST28(160ms)
        val atstCmds = arrayOf("ATST0C", "ATST14", "ATST20", "ATST28")
        if (!useCaf0Stream) {
            sendCommand(input, output, atstCmds[atstLevel], 500L)
        }

        val livePollCmd = if (useCaf0Stream) "CAF0_2100" else "2100"

        var voltage = initialVoltage
        var udsCoolantC: Int? = if (supportsUdsEct) udsEctTest!![3] - 40 else null
        var lastVoltMs = System.currentTimeMillis()
        var lastGoodFrameMs = System.currentTimeMillis()
        var cleanStreak = 0
        var consecutiveMisses = 0
        lastSampleMs = System.currentTimeMillis()

        diagLogger.logEvent(
            event = "INIT",
            cmd = livePollCmd,
            rawLines = probeLines,
            note = "udsRpm=$supportsUdsRpm udsEct=$supportsUdsEct caf0=$useCaf0Stream caf0Hint=$caf0UseHint baseFrames=$baselineFrames atst=${atstCmds[atstLevel]}"
        )

        while (workerJob?.isActive == true && autoReconnectEnabled) {
            if (pendingBlockScan) {
                pendingBlockScan = false
                // Wide sweep across Suzuki KWP2000 21 xx namespace, verifying exact LID match
                val scanRanges = (0x01..0x2F).toList() + (0x40..0x5F).toList() + (0x80..0xCF).toList()
                val found = mutableListOf<String>()
                if (useCaf0Stream) {
                    // Also re-capture full 146B 2100 at current RPM/load for comparison
                    val (full2100, _) = readIsoTpChunkedCaf0(input, output, "2100", useFrameHint = caf0UseHint)
                    if (full2100 != null && full2100.size > 2) {
                        val hex = full2100.drop(2).joinToString(" ") { "%02X".format(it) }
                        diagLogger.logEvent("BLOCK_SCAN", cmd = "2100", note = "len=${full2100.size - 2} hex=$hex")
                    }
                    for (lidInt in scanRanges) {
                        if (workerJob?.isActive != true) break
                        val lid = "%02X".format(lidInt)
                        val t0 = System.currentTimeMillis()
                        val (bPayload, _) = readIsoTpChunkedCaf0(input, output, "21$lid", useFrameHint = caf0UseHint)
                        val dt = (System.currentTimeMillis() - t0).toInt()
                        if (bPayload != null && bPayload.size >= 2 && bPayload[0] == 0x61 && bPayload[1] == lidInt) {
                            val hex = bPayload.drop(2).joinToString(" ") { "%02X".format(it) }
                            found.add("21$lid(${bPayload.size - 2}B)")
                            diagLogger.logEvent(
                                event = "BLOCK_SCAN",
                                cmd = "21$lid",
                                rttMs = dt,
                                note = "len=${bPayload.size - 2} hex=$hex"
                            )
                        }
                    }
                } else {
                    sendCommand(input, output, "ATST20", 450L)
                    for (lidInt in scanRanges) {
                        if (workerJob?.isActive != true) break
                        val lid = "%02X".format(lidInt)
                        val t0 = System.currentTimeMillis()
                        val bLines = sendLines(input, output, "21$lid", 1100L)
                        val dt = (System.currentTimeMillis() - t0).toInt()
                        val bPayload = parseIsoTpCan(bLines)
                        if (bPayload != null && bPayload.size >= 2 && bPayload[0] == 0x61 && bPayload[1] == lidInt) {
                            val hex = bPayload.drop(2).joinToString(" ") { "%02X".format(it) }
                            found.add("21$lid(${bPayload.size - 2}B)")
                            diagLogger.logEvent(
                                event = "BLOCK_SCAN",
                                cmd = "21$lid",
                                rttMs = dt,
                                rawLines = bLines,
                                note = "len=${bPayload.size - 2} hex=$hex"
                            )
                        }
                    }
                    sendCommand(input, output, atstCmds[atstLevel], 450L)
                }
                diagLogger.logEvent("BLOCK_SCAN_DONE", note = "found=${found.joinToString(",")}")
                diagLogger.flushNow()
                lastGoodFrameMs = System.currentTimeMillis()
                lastSampleMs = lastGoodFrameMs
                continue
            }

            val cycleStart = System.currentTimeMillis()
            if (cycleStart - lastVoltMs >= 10_000L) {
                parseVoltage(sendCommand(input, output, "ATRV", 350L))?.let { voltage = it }
                if (supportsUdsEct) {
                    val ect = parseIsoTpCan(sendLines(input, output, "22F4051", 350L))
                        ?: parseIsoTpCan(sendLines(input, output, "22F405", 350L))
                    if (ect != null && ect.size >= 4 && ect[0] == 0x62 && ect[1] == 0xF4 && ect[2] == 0x05) {
                        udsCoolantC = ect[3] - 40
                    }
                }
                lastVoltMs = cycleStart
            }

            val pollStart = System.currentTimeMillis()

            // Path A: Single-frame UDS 22 F4 0C (ultra-low latency ~18-25ms, zero multi-frame drops)
            if (supportsUdsRpm) {
                val udsLines = sendLines(input, output, "22F40C1", 350L)
                val udsPayload = parseIsoTpCan(udsLines)
                val now = System.currentTimeMillis()
                val rttMs = (now - pollStart).toInt().coerceAtLeast(1)

                if (udsPayload != null && udsPayload.size >= 5 &&
                    udsPayload[0] == 0x62 && udsPayload[1] == 0xF4 && udsPayload[2] == 0x0C
                ) {
                    lastGoodFrameMs = now
                    consecutiveMisses = 0
                    val raw = (udsPayload[3] shl 8) or udsPayload[4]
                    val unfilteredRpm = raw / 4
                    val rpm = filterRpmGlitch(unfilteredRpm)
                    val dtSec = max(0.012, (now - lastSampleMs) / 1000.0)
                    lastSampleMs = now

                    val throttlePct = ((rpm - 700).coerceAtLeast(0) / 5300.0 * 80.0).coerceIn(0.0, 100.0)
                    val fuelLh = estimateSwiftFuelLh(rpm, throttlePct)
                    tripFuelLiters += (fuelLh / 3600.0) * dtSec
                    val gpsSpeed = gpsTracker.speedKmh.value
                    val gpsDist = gpsTracker.tripDistanceKm.value

                    publishMetrics(
                        connState = ConnectionState.LIVE_KWP2000,
                        statusMsg = "UDS-CAN Fast",
                        deviceName = devName,
                        protocolLabel = "UDS-CAN 500k",
                        vin = vin,
                        ecuSw = ecuSw,
                        dtcCount = dtcCount,
                        voltage = voltage,
                        rpm = rpm,
                        rawRpm = raw,
                        coolantC = udsCoolantC,
                        engineTempC = udsCoolantC,
                        tempLabel = "UDS 22F405",
                        throttlePct = throttlePct,
                        throttleLabel = "RPM Load",
                        fuelLh = fuelLh,
                        fuelLabel = "K12M Model",
                        speedKmh = gpsSpeed,
                        speedLabel = if (gpsTracker.gpsActive.value) "GPS" else "WAIT",
                        tripDistKm = gpsDist,
                        dtSec = dtSec,
                        latencyMs = rttMs,
                        kwpBytes = emptyList()
                    )
                    diagLogger.logSample(
                        event = if (rpm != unfilteredRpm) "GLITCH_HOLD" else "SAMPLE",
                        cmd = "22F40C1",
                        rttMs = rttMs,
                        hz = _state.value.sampleHz,
                        rawRpm = raw,
                        rpmUnfiltered = unfilteredRpm,
                        rpmDisplayed = rpm,
                        coolantC = udsCoolantC,
                        engineTempC = udsCoolantC,
                        tpsPct = throttlePct,
                        speedKmh = gpsSpeed,
                        fuelMlPerSec = fuelLh / 3.6,
                        tripFuelMl = tripFuelLiters * 1000.0,
                        voltage = voltage,
                        dtcCount = dtcCount,
                        kwpBytes = emptyList(),
                        rawLines = if (rpm != unfilteredRpm) udsLines else emptyList()
                    )
                    continue
                }
            }

            // Path B: KWP2000 21 00 multi-frame stream
            // Either ATCAF0 chunked ISO-TP (all 146 bytes, BS=4, zero stalls) or
            // ATCAF1 fallback with 1300ms read timeout so 850ms 2100 replies are never cut off mid-flight!
            val lines: List<String>
            val payload: List<Int>?
            if (useCaf0Stream) {
                val res = readIsoTpChunkedCaf0(input, output, "2100", useFrameHint = caf0UseHint)
                payload = res.first
                lines = res.second
            } else {
                lines = sendLines(input, output, livePollCmd, 1300L)
                payload = parseIsoTpCan(lines)
            }
            val now = System.currentTimeMillis()
            val rttMs = (now - pollStart).toInt().coerceAtLeast(1)

            val cal = calibration
            val minNeededBytes = max(28, cal.byteIndex + cal.widthBytes + 2)
            if (payload != null && payload.size >= minNeededBytes && payload[0] == 0x61 && payload[1] == 0x00) {
                lastGoodFrameMs = now
                consecutiveMisses = 0
                cleanStreak++

                // After 40 consecutive clean frames in ATCAF1 mode, tighten ATST
                if (!useCaf0Stream && cleanStreak == 40 && atstLevel > 0) {
                    atstLevel = 0
                    sendCommand(input, output, atstCmds[atstLevel], 400L)
                    diagLogger.logEvent("TIMEOUT_STEP", cmd = atstCmds[atstLevel], note = "tighten")
                }

                val body = payload.drop(2)
                val dtSec = max(0.012, (now - lastSampleMs) / 1000.0)
                lastSampleMs = now

                val rawRpm = if (cal.widthBytes == 2) {
                    (body[cal.byteIndex] shl 8) or body[cal.byteIndex + 1]
                } else {
                    body[cal.byteIndex]
                }

                // Ignore 0xFFFF invalid sentinel and guard against transient gear-shift zero dropouts
                val candidateRpm = if (rawRpm == 0xFFFF) {
                    lastValidRpm
                } else {
                    (rawRpm * cal.scale).roundToInt().coerceIn(0, SwiftSpecs.MAX_RPM)
                }
                val rpm = filterRpmGlitch(candidateRpm)

                // Decoded thermal channels with median-of-3 spike rejection
                val rawCoolant = if (supportsUdsEct && udsCoolantC != null) {
                    udsCoolantC
                } else if (body.size > cal.coolantByteIndex) {
                    cal.decodeTempByte(body[cal.coolantByteIndex])
                } else null

                val rawEngTemp = if (body.size > cal.engineTempByteIndex) {
                    cal.decodeTempByte(body[cal.engineTempByteIndex])
                } else rawCoolant

                val coolantC = medianFilter(coolantWindow, rawCoolant)
                val engineTempC = medianFilter(engineTempWindow, rawEngTemp ?: coolantC)

                // Live load/throttle estimation from 21 00 byte[27] + RPM response
                val throttlePct = if (body.size > cal.throttleByteIndex && body[cal.throttleByteIndex] != 0xFF) {
                    val b = body[cal.throttleByteIndex]
                    val delta = (b - cal.throttleIdleBaseline).coerceAtLeast(0)
                    val rpmLoadBoost = ((rpm - 750).coerceAtLeast(0) / 5250.0) * 65.0
                    min(100.0, max(delta * 1.15, rpmLoadBoost * 0.65 + delta * 0.65))
                } else {
                    ((rpm - 700).coerceAtLeast(0) / 5300.0 * 80.0).coerceIn(0.0, 100.0)
                }

                val fuelLh = estimateSwiftFuelLh(rpm, throttlePct)
                tripFuelLiters += (fuelLh / 3600.0) * dtSec

                val gpsSpeed = gpsTracker.speedKmh.value
                val gpsDist = gpsTracker.tripDistanceKm.value

                publishMetrics(
                    connState = ConnectionState.LIVE_KWP2000,
                    statusMsg = if (useCaf0Stream) "KWP 146B (${body.size}B)" else "KWP (${livePollCmd}/${atstCmds[atstLevel].removePrefix("ATST")})",
                    deviceName = devName,
                    protocolLabel = "KWP2000-CAN 500k",
                    vin = vin,
                    ecuSw = ecuSw,
                    dtcCount = dtcCount,
                    voltage = voltage,
                    rpm = rpm,
                    rawRpm = rawRpm,
                    coolantC = coolantC,
                    engineTempC = engineTempC,
                    tempLabel = if (supportsUdsEct) "UDS 22F405" else "B${cal.coolantByteIndex}/B${cal.engineTempByteIndex}",
                    throttlePct = throttlePct,
                    throttleLabel = "KWP B${cal.throttleByteIndex}",
                    fuelLh = fuelLh,
                    fuelLabel = "K12M Model",
                    speedKmh = gpsSpeed,
                    speedLabel = if (gpsTracker.gpsActive.value) "GPS" else "WAIT",
                    tripDistKm = gpsDist,
                    dtSec = dtSec,
                    latencyMs = rttMs,
                    kwpBytes = body
                )
                val glitchHeld = (rpm != candidateRpm) || rawRpm == 0xFFFF
                diagLogger.logSample(
                    event = if (glitchHeld) "GLITCH_HOLD" else "SAMPLE",
                    cmd = livePollCmd,
                    rttMs = rttMs,
                    hz = _state.value.sampleHz,
                    rawRpm = rawRpm,
                    rpmUnfiltered = candidateRpm,
                    rpmDisplayed = rpm,
                    coolantC = coolantC,
                    engineTempC = engineTempC,
                    tpsPct = throttlePct,
                    speedKmh = gpsSpeed,
                    fuelMlPerSec = fuelLh / 3.6,
                    tripFuelMl = tripFuelLiters * 1000.0,
                    voltage = voltage,
                    dtcCount = dtcCount,
                    kwpBytes = body,
                    rawLines = if (glitchHeld) lines else emptyList()
                )
            } else {
                // Transient miss (e.g. gear shift / CAN busy): hold last valid RPM, do NOT drop to 0 or kill socket!
                consecutiveMisses++
                cleanStreak = 0
                lastElmCmdSent = null
                diagLogger.logEvent(
                    event = "MISS",
                    cmd = livePollCmd,
                    rttMs = rttMs,
                    rawLines = lines,
                    note = "miss#$consecutiveMisses payloadLen=${payload?.size ?: 0} atst=${atstCmds[atstLevel]}"
                )

                if (useCaf0Stream && consecutiveMisses >= 3) {
                    // Fall back cleanly to ATCAF1 if ATCAF0 loses sync
                    useCaf0Stream = false
                    sendCommand(input, output, "ATCAF1", 500L)
                    sendCommand(input, output, atstCmds[atstLevel], 500L)
                    diagLogger.logEvent("CAF0_RUNTIME_FALLBACK", cmd = "2100", note = "switched back to ATCAF1")
                } else if (!useCaf0Stream && consecutiveMisses == 2 && atstLevel < atstCmds.lastIndex) {
                    atstLevel++
                    sendCommand(input, output, atstCmds[atstLevel], 450L)
                    diagLogger.logEvent("TIMEOUT_STEP", cmd = atstCmds[atstLevel], note = "relax")
                } else if (consecutiveMisses == 4) {
                    // Poke ECU with TesterPresent to keep KWP session alive
                    val tpCmd = if (useCaf0Stream) "013E000000000000" else "3E"
                    val tpReply = sendLines(input, output, tpCmd, 400L)
                    diagLogger.logEvent("TESTER_PRESENT", cmd = tpCmd, rawLines = tpReply)
                }

                // Only declare link lost after continuous 4s silence (ignition off / scanner powered off)
                if (now - lastGoodFrameMs >= SILENCE_TIMEOUT_MS) {
                    throw IOException("ECU silent (ignition off)")
                }
                delay(15L)
            }
        }
    }

    private suspend fun streamStandardObd(
        input: InputStream,
        output: OutputStream,
        devName: String,
        initialVoltage: Double?
    ) {
        val proto = sendCommand(input, output, "ATDP", 900L)
        sendCommand(input, output, "ATAT2", 500L)
        sendCommand(input, output, "ATST0C", 500L)

        // Probe single-frame response count hint ("010C1") for instant ELM327 turnaround
        val fastProbe = parseObdPid(sendLines(input, output, "010C1", 450L), "41", "0C")
        val frameHint = if (fastProbe != null && fastProbe.size >= 2) "1" else ""

        var voltage = initialVoltage
        var coolantC: Int? = null
        var engineTempC: Int? = null
        var throttlePct: Double? = null
        var obdSpeed: Double? = null
        var mafGs: Double? = null

        var tpsMisses = 0
        var spdMisses = 0
        var mafMisses = 0
        var oilMisses = 0
        var iatMisses = 0

        var cycle = 0
        var slowIndex = 0
        var lastSlowMs = 0L
        var lastGoodMs = System.currentTimeMillis()
        lastSampleMs = System.currentTimeMillis()

        diagLogger.startNewSession(
            deviceName = devName,
            protocol = proto,
            vin = "",
            ecuSw = "Standard OBD-II ECU",
            calibration = calibration
        )
        diagLogger.logEvent("INIT", cmd = "010C$frameHint", note = "proto=$proto hint=$frameHint")

        while (workerJob?.isActive == true && autoReconnectEnabled) {
            val pollStart = System.currentTimeMillis()
            val rpmLines = sendLines(input, output, "010C$frameHint", 400L)
            val rpmB = parseObdPid(rpmLines, "41", "0C")
            val nowRpm = System.currentTimeMillis()

            if (rpmB == null || rpmB.size < 2) {
                diagLogger.logEvent("MISS", cmd = "010C$frameHint", rttMs = (nowRpm - pollStart).toInt(), rawLines = rpmLines)
                if (nowRpm - lastGoodMs >= SILENCE_TIMEOUT_MS) {
                    throw IOException("OBD-II silent (ignition off)")
                }
                delay(15L)
                continue
            }
            lastGoodMs = nowRpm
            val unfilteredRpm = ((rpmB[0] shl 8) or rpmB[1]) / 4
            val rpm = filterRpmGlitch(unfilteredRpm)

            if (cycle % 2 == 0) {
                if (tpsMisses < 3) {
                    val tpsB = parseObdPid(sendLines(input, output, "0111$frameHint", 300L), "41", "11")
                    if (tpsB != null && tpsB.isNotEmpty()) {
                        throttlePct = tpsB[0] * 100.0 / 255.0
                        tpsMisses = 0
                    } else {
                        tpsMisses++
                    }
                }
            } else if (cycle % 4 == 1) {
                if (spdMisses < 3) {
                    val spdB = parseObdPid(sendLines(input, output, "010D$frameHint", 300L), "41", "0D")
                    if (spdB != null && spdB.isNotEmpty()) {
                        obdSpeed = spdB[0].toDouble()
                        spdMisses = 0
                    } else {
                        spdMisses++
                    }
                }
            } else {
                if (mafMisses < 3) {
                    val mafB = parseObdPid(sendLines(input, output, "0110$frameHint", 300L), "41", "10")
                    if (mafB != null && mafB.size >= 2) {
                        mafGs = ((mafB[0] shl 8) or mafB[1]) / 100.0
                        mafMisses = 0
                    } else {
                        mafMisses++
                    }
                }
            }

            val now = System.currentTimeMillis()
            if (now - lastSlowMs >= 3000L) {
                when (slowIndex % 4) {
                    0 -> parseVoltage(sendCommand(input, output, "ATRV", 350L))?.let { voltage = it }
                    1 -> parseObdPid(sendLines(input, output, "0105$frameHint", 350L), "41", "05")
                        ?.firstOrNull()?.let { coolantC = medianFilter(coolantWindow, it - 40) }
                    2 -> if (oilMisses < 3) {
                        val oil = parseObdPid(sendLines(input, output, "015C$frameHint", 350L), "41", "5C")
                            ?.firstOrNull()?.let { it - 40 }
                        if (oil != null) {
                            engineTempC = medianFilter(engineTempWindow, oil)
                            oilMisses = 0
                        } else {
                            oilMisses++
                        }
                    }
                    3 -> if (oilMisses >= 3 && iatMisses < 3) {
                        val iat = parseObdPid(sendLines(input, output, "010F$frameHint", 350L), "41", "0F")
                            ?.firstOrNull()?.let { it - 40 }
                        if (iat != null) {
                            engineTempC = medianFilter(engineTempWindow, iat)
                            iatMisses = 0
                        } else {
                            iatMisses++
                        }
                    } else if (engineTempC == null) {
                        engineTempC = coolantC
                    }
                }
                slowIndex++
                lastSlowMs = now
            }

            val endMs = System.currentTimeMillis()
            val dtSec = max(0.012, (endMs - lastSampleMs) / 1000.0)
            lastSampleMs = endMs
            val rttMs = (endMs - pollStart).toInt().coerceAtLeast(1)
            cycle++

            val maf = mafGs
            val fuelLh = if (maf != null && maf > 0.1) {
                maf * 0.3285
            } else {
                estimateSwiftFuelLh(rpm, throttlePct ?: 10.0)
            }
            val speedKmh = obdSpeed ?: gpsTracker.speedKmh.value
            tripDistanceFallbackKm += (speedKmh / 3600.0) * dtSec
            tripFuelLiters += (fuelLh / 3600.0) * dtSec

            publishMetrics(
                connState = ConnectionState.LIVE_OBD,
                statusMsg = "OBD-II Live ($proto)",
                deviceName = devName,
                protocolLabel = proto,
                vin = "",
                ecuSw = "Standard OBD-II ECU",
                dtcCount = null,
                voltage = voltage,
                rpm = rpm,
                rawRpm = rpm * 4,
                coolantC = coolantC,
                engineTempC = engineTempC ?: coolantC,
                tempLabel = "OBD 0105 / 015C",
                throttlePct = throttlePct,
                throttleLabel = "OBD 0111",
                fuelLh = fuelLh,
                fuelLabel = if (maf != null) "OBD MAF 0110" else "K12M Model",
                speedKmh = speedKmh,
                speedLabel = if (obdSpeed != null) "OBD" else "GPS",
                tripDistKm = if (obdSpeed != null) tripDistanceFallbackKm else gpsTracker.tripDistanceKm.value,
                dtSec = dtSec,
                latencyMs = rttMs,
                kwpBytes = emptyList()
            )
            diagLogger.logSample(
                event = if (rpm != unfilteredRpm) "GLITCH_HOLD" else "SAMPLE",
                cmd = "010C$frameHint",
                rttMs = rttMs,
                hz = _state.value.sampleHz,
                rawRpm = unfilteredRpm * 4,
                rpmUnfiltered = unfilteredRpm,
                rpmDisplayed = rpm,
                coolantC = coolantC,
                engineTempC = engineTempC ?: coolantC,
                tpsPct = throttlePct,
                speedKmh = speedKmh,
                fuelMlPerSec = fuelLh / 3.6,
                tripFuelMl = tripFuelLiters * 1000.0,
                voltage = voltage,
                dtcCount = null,
                kwpBytes = emptyList(),
                rawLines = if (rpm != unfilteredRpm) rpmLines else emptyList()
            )
        }
    }

    /**
     * Prevents false drop-to-zero RPM glitches during gear shifts / overrun / CAN transients:
     * requires 3 consecutive confirmed zero readings if the engine was spinning >= 900 RPM.
     */
    private fun filterRpmGlitch(candidateRpm: Int): Int {
        if (candidateRpm == 0 && lastValidRpm >= 900) {
            consecutiveZeroRpmFrames++
            if (consecutiveZeroRpmFrames < 3) {
                return lastValidRpm
            }
        } else {
            consecutiveZeroRpmFrames = 0
        }
        if (candidateRpm > 0) {
            lastValidRpm = candidateRpm
        } else if (consecutiveZeroRpmFrames >= 3) {
            lastValidRpm = 0
        }
        return candidateRpm
    }

    private fun medianFilter(window: ArrayDeque<Int>, value: Int?): Int? {
        if (value == null) return window.lastOrNull()
        window.addLast(value)
        while (window.size > 3) window.removeFirst()
        val sorted = window.sorted()
        return sorted[sorted.size / 2]
    }

    /**
     * 2022 Suzuki Swift 1.2 (K12M, 1197 cc) fuel flow model (L/h):
     * Anchored to ~0.60 L/h warm idle at 750 RPM and scales with RPM & throttle/load.
     */
    private fun estimateSwiftFuelLh(rpm: Int, throttlePct: Double): Double {
        if (rpm < 250) return 0.0
        val rpmFactor = rpm / 750.0
        val loadFactor = 1.0 + 2.6 * (throttlePct.coerceIn(0.0, 100.0) / 100.0)
        return (SwiftSpecs.IDLE_FUEL_L_PER_H * rpmFactor * loadFactor).coerceIn(0.25, 22.0)
    }

    private fun publishMetrics(
        connState: ConnectionState,
        statusMsg: String,
        deviceName: String,
        protocolLabel: String,
        vin: String,
        ecuSw: String,
        dtcCount: Int?,
        voltage: Double?,
        rpm: Int,
        rawRpm: Int?,
        coolantC: Int?,
        engineTempC: Int?,
        tempLabel: String,
        throttlePct: Double?,
        throttleLabel: String,
        fuelLh: Double,
        fuelLabel: String,
        speedKmh: Double,
        speedLabel: String,
        tripDistKm: Double,
        dtSec: Double,
        latencyMs: Int,
        kwpBytes: List<Int>
    ) {
        if (rpm > 0) {
            peakRpm = max(peakRpm, rpm)
            minRpm = min(minRpm, rpm)
        }

        // Feed live sample into crash-safe TripHistoryRepository
        val (durSec, idleSec) = tripHistory.recordLiveSample(
            rpm = rpm,
            speedKmh = speedKmh,
            throttlePct = throttlePct,
            fuelLh = fuelLh,
            coolantC = coolantC,
            engineTempC = engineTempC,
            dtSec = dtSec,
            tripDistKm = tripDistKm,
            fuelPriceZarPerL = fuelPriceProvider()
        )
        tripDurationSec = durSec
        tripIdleSec = idleSec

        val now = System.currentTimeMillis()
        sampleWindowMs.addLast(now)
        while (sampleWindowMs.isNotEmpty() && now - sampleWindowMs.first() > 3000L) {
            sampleWindowMs.removeFirst()
        }
        val hz = if (sampleWindowMs.size >= 2) {
            val spanSec = (sampleWindowMs.last() - sampleWindowMs.first()) / 1000.0
            if (spanSec > 0.0) (sampleWindowMs.size - 1) / spanSec else 0.0
        } else 0.0

        val instL100 = if (speedKmh >= 3.0 && fuelLh > 0.05) {
            ((fuelLh / speedKmh) * 100.0).coerceIn(1.0, 45.0)
        } else null
        val instKmL = if (speedKmh >= 3.0 && fuelLh > 0.05) {
            (speedKmh / fuelLh).coerceIn(2.0, 40.0)
        } else null

        val avgL100 = if (tripDistKm >= 0.05 && tripFuelLiters > 0.001) {
            ((tripFuelLiters / tripDistKm) * 100.0).coerceIn(1.0, 45.0)
        } else null
        val avgKmL = if (tripDistKm >= 0.05 && tripFuelLiters > 0.001) {
            (tripDistKm / tripFuelLiters).coerceIn(2.0, 40.0)
        } else null

        _state.value = TelemetryState(
            connectionState = connState,
            statusMessage = statusMsg,
            deviceName = deviceName,
            protocolLabel = protocolLabel,
            vin = vin,
            ecuSoftware = ecuSw,
            dtcCount = dtcCount,
            voltage = voltage,
            rpm = rpm,
            peakRpm = peakRpm,
            minRpm = if (minRpm == Int.MAX_VALUE) 0 else minRpm,
            rawRpmValue = rawRpm,
            coolantTempC = coolantC,
            engineTempC = engineTempC,
            tempSourceLabel = tempLabel,
            throttlePct = throttlePct,
            throttleSourceLabel = throttleLabel,
            fuelConsumptionLh = fuelLh,
            fuelSourceLabel = fuelLabel,
            speedKmh = speedKmh,
            speedSourceLabel = speedLabel,
            fuelEconomyL100km = instL100,
            fuelEconomyKmPerL = instKmL,
            tripDistanceKm = tripDistKm,
            tripFuelLiters = tripFuelLiters,
            tripDurationSec = tripDurationSec,
            tripIdleSec = tripIdleSec,
            tripAvgL100km = avgL100,
            tripAvgKmPerL = avgKmL,
            sampleHz = hz,
            latencyMs = latencyMs,
            kwpBytes = kwpBytes,
            calibration = calibration
        )
    }

    private fun sendLines(
        input: InputStream,
        output: OutputStream,
        cmd: String,
        timeoutMs: Long,
        allowRepeatShortcut: Boolean = false
    ): List<String> {
        val drainBuf = ByteArray(256)
        while (true) {
            val avail = input.available()
            if (avail <= 0) break
            input.read(drainBuf, 0, min(avail, drainBuf.size))
        }

        val trimmed = cmd.trim()
        // Never use bare "\r" repeat shortcut: budget ELM327 v1.5 clones ignore it and stall for timeoutMs!
        val wireCmd = "$trimmed\r"
        lastElmCmdSent = trimmed
        output.write(wireCmd.toByteArray(Charsets.US_ASCII))
        output.flush()

        val sb = StringBuilder(128)
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(256)
        while (System.currentTimeMillis() < deadline) {
            val avail = input.available()
            if (avail > 0) {
                val n = input.read(buf, 0, min(avail, buf.size))
                if (n > 0) {
                    val chunk = String(buf, 0, n, Charsets.US_ASCII)
                    sb.append(chunk)
                    if (chunk.indexOf('>') >= 0) break
                }
            } else {
                // Precise 0.5ms park avoids Android Thread.sleep timer-slack latency
                LockSupport.parkNanos(500_000L)
            }
        }
        val lines = sb.toString()
            .replace('\r', '\n')
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != ">" }
        return if (lines.isNotEmpty() && lines[0].equals(trimmed, ignoreCase = true)) {
            lines.drop(1)
        } else lines
    }

    private fun sendCommand(input: InputStream, output: OutputStream, cmd: String, timeoutMs: Long): String {
        lastElmCmdSent = null
        return sendLines(input, output, cmd, timeoutMs, allowRepeatShortcut = false).joinToString(" | ")
    }

    private fun countPositiveRxFrames(lines: List<String>, rxId: String = "7E8"): Int {
        var count = 0
        for (line in lines) {
            val clean = line.replace(" ", "").uppercase()
            if (clean.startsWith(rxId)) {
                val hex = clean.substring(rxId.length)
                // Exclude 7F xx 78 ResponsePending frames from count
                if (!hex.startsWith("037F")) count++
            }
        }
        return count
    }

    /**
     * Manual ISO-TP (ISO 15765-2) chunked multi-frame reader using ATCAF0 + Flow Control BS=4.
     * Bypasses the 5-frame CAN RX buffer truncation of ELM327 v1.5 clones to read full 146-byte
     * Suzuki KWP2000 responses (e.g. 21 00) cleanly with zero alternating ISO-TP stalls.
     */
    private fun readIsoTpChunkedCaf0(
        input: InputStream,
        output: OutputStream,
        reqHex: String,
        useFrameHint: Boolean,
        rxId: String = "7E8"
    ): Pair<List<Int>?, List<String>> {
        val reqClean = reqHex.replace(" ", "").uppercase()
        val reqLen = reqClean.length / 2
        if (reqLen !in 1..7) return null to emptyList()
        val padded = ("%02X".format(reqLen) + reqClean).padEnd(16, '0')
        val sfCmd = if (useFrameHint) "$padded 1" else padded

        val allRaw = mutableListOf<String>()
        val firstLines = sendLines(input, output, sfCmd, 500L)
        allRaw.addAll(firstLines)

        val firstFrames = extractRxFrames(firstLines, rxId)
        if (firstFrames.isEmpty()) return null to allRaw

        // Check for Single Frame response first (skipping 7F xx 78 ResponsePending)
        for (f in firstFrames) {
            val pci = f[0].toInt() and 0xF0
            if (pci == 0x00) {
                val len = f[0].toInt() and 0x0F
                val data = f.drop(1).take(len).map { it.toInt() and 0xFF }
                if (data.size >= 3 && data[0] == 0x7F && data[2] == 0x78) continue
                return data to allRaw
            }
        }

        // Handle Multi-Frame First Frame (PCI 0x10)
        val ff = firstFrames.firstOrNull { (it[0].toInt() and 0xF0) == 0x10 && it.size >= 2 }
            ?: return null to allRaw
        val totalLen = ((ff[0].toInt() and 0x0F) shl 8) or (ff[1].toInt() and 0xFF)
        if (totalLen <= 0 || totalLen > 512) return null to allRaw

        val out = mutableListOf<Int>()
        ff.drop(2).forEach { out.add(it.toInt() and 0xFF) }

        var chunks = 0
        while (out.size < totalLen && chunks < 12) {
            chunks++
            val remainingBytes = totalLen - out.size
            val remainingFrames = (remainingBytes + 6) / 7
            val bs = min(4, remainingFrames)
            // ISO-TP Flow Control: FS=0 (CTS), BS=bs (<=4), STmin=5ms
            val fcPadded = "30%02X050000000000".format(bs)
            val fcCmd = if (useFrameHint) "$fcPadded $bs" else fcPadded
            val cfLines = sendLines(input, output, fcCmd, 450L)
            allRaw.addAll(cfLines)

            val cfFrames = extractRxFrames(cfLines, rxId).filter { (it[0].toInt() and 0xF0) == 0x20 }
            if (cfFrames.isEmpty()) break
            for (cf in cfFrames) {
                cf.drop(1).forEach { out.add(it.toInt() and 0xFF) }
            }
        }

        return out.take(totalLen) to allRaw
    }

    private fun extractRxFrames(lines: List<String>, rxId: String = "7E8"): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        for (line in lines) {
            val clean = line.replace(" ", "").uppercase()
            if (clean.startsWith(rxId)) {
                val hex = clean.substring(rxId.length)
                if (hex.length >= 4 && hex.length % 2 == 0) {
                    hexToBytes(hex)?.let { frames.add(it) }
                }
            }
        }
        return frames
    }

    /**
     * Reassembles ISO-TP (ISO 15765-2) CAN payload from ELM327 ATH1+ATS0 lines.
     * Skips KWP2000/UDS 7F xx 78 (ResponsePending) frames so multi-frame 61 00 replies
     * are never discarded during ECU busy spikes (e.g. gear shifts).
     */
    private fun parseIsoTpCan(lines: List<String>, rxId: String = "7E8"): List<Int>? {
        val frames = mutableListOf<ByteArray>()
        for (line in lines) {
            val clean = line.replace(" ", "").uppercase()
            if (clean.startsWith(rxId)) {
                val hex = clean.substring(rxId.length)
                if (hex.length >= 4 && hex.length % 2 == 0) {
                    hexToBytes(hex)?.let { frames.add(it) }
                }
            }
        }
        if (frames.isEmpty()) return null

        // Prefer First Frame (0x10) for multi-frame payloads (ignores preceding 7F xx 78 single frames)
        val firstMultiIdx = frames.indexOfFirst { (it[0].toInt() and 0xF0) == 0x10 && it.size >= 2 }
        if (firstMultiIdx >= 0) {
            val first = frames[firstMultiIdx]
            val totalLen = ((first[0].toInt() and 0x0F) shl 8) or (first[1].toInt() and 0xFF)
            val out = mutableListOf<Int>()
            first.drop(2).forEach { out.add(it.toInt() and 0xFF) }
            for (i in (firstMultiIdx + 1) until frames.size) {
                val f = frames[i]
                if ((f[0].toInt() and 0xF0) == 0x20) {
                    f.drop(1).forEach { out.add(it.toInt() and 0xFF) }
                }
            }
            return out.take(totalLen)
        }

        // Otherwise return first positive Single Frame (skip 7F xx 78 responsePending)
        for (f in frames) {
            val pci = f[0].toInt() and 0xF0
            if (pci == 0x00) {
                val len = f[0].toInt() and 0x0F
                val data = f.drop(1).take(len).map { it.toInt() and 0xFF }
                if (data.size >= 3 && data[0] == 0x7F && data[2] == 0x78) continue
                return data
            }
        }
        return null
    }

    private fun parseObdPid(lines: List<String>, modeResp: String, pid: String): List<Int>? {
        val marker = (modeResp + pid).uppercase()
        for (line in lines) {
            val clean = line.replace(" ", "").uppercase()
            val idx = clean.indexOf(marker)
            if (idx >= 0) {
                val tail = clean.substring(idx + marker.length)
                if (tail.length >= 2 && tail.length % 2 == 0) {
                    return hexToBytes(tail)?.map { it.toInt() and 0xFF }
                }
            }
        }
        return null
    }

    private fun hexToBytes(hex: String): ByteArray? {
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun parseVoltage(raw: String): Double? {
        // Require a decimal value (e.g. "13.7V") in realistic automotive range so "7E8" CAN headers
        // never get misparsed as "7.00V"!
        val m = Regex("(\\d{1,2}\\.\\d{1,2})\\s*V?", RegexOption.IGNORE_CASE).find(raw)
        val v = m?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        return if (v in 6.0..18.5) v else null
    }

    private fun closeSocketQuietly() {
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
    }
}
