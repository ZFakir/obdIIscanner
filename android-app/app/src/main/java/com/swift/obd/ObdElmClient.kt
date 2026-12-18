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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Direct Android Classic Bluetooth SPP (RFCOMM) ELM327 OBD-II &
 * 2022 Suzuki Swift 1.2 (K12M / Bosch ME17.9.61) KWP2000-over-CAN engine.
 */
class ObdElmClient(
    private val scope: CoroutineScope,
    private val gpsTracker: GpsSpeedTracker,
    initialCalibration: RpmCalibration
) {
    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private val _state = MutableStateFlow(TelemetryState(calibration = initialCalibration))
    val state: StateFlow<TelemetryState> = _state.asStateFlow()

    @Volatile
    private var calibration: RpmCalibration = initialCalibration

    private var workerJob: Job? = null
    private var activeSocket: BluetoothSocket? = null

    private var peakRpm = 0
    private var minRpm = Int.MAX_VALUE
    private var tripFuelLiters = 0.0
    private var tripDistanceFallbackKm = 0.0
    private var lastSampleMs = 0L
    private val sampleWindowMs = ArrayDeque<Long>()

    fun updateCalibration(newCal: RpmCalibration) {
        calibration = newCal
        peakRpm = 0
        minRpm = Int.MAX_VALUE
        _state.value = _state.value.copy(
            calibration = newCal,
            peakRpm = 0,
            minRpm = 0
        )
    }

    fun resetFuelUsed() {
        tripFuelLiters = 0.0
        _state.value = _state.value.copy(
            tripFuelLiters = 0.0,
            tripAvgL100km = null,
            tripAvgKmPerL = null
        )
    }

    fun resetTripAndPeaks() {
        peakRpm = 0
        minRpm = Int.MAX_VALUE
        tripFuelLiters = 0.0
        tripDistanceFallbackKm = 0.0
        gpsTracker.resetTripDistance()
        _state.value = _state.value.copy(
            peakRpm = 0,
            minRpm = 0,
            tripDistanceKm = 0.0,
            tripFuelLiters = 0.0,
            tripAvgL100km = null,
            tripAvgKmPerL = null
        )
    }

    fun disconnect() {
        workerJob?.cancel()
        workerJob = null
        closeSocketQuietly()
        _state.value = _state.value.copy(
            connectionState = ConnectionState.DISCONNECTED,
            statusMessage = "Disconnected",
            sampleHz = 0.0
        )
    }

    fun startDemo() {
        disconnect()
        workerJob = scope.launch(Dispatchers.Default) {
            val t0 = System.currentTimeMillis()
            lastSampleMs = t0
            while (isActive) {
                val now = System.currentTimeMillis()
                val dtSec = max(0.05, (now - lastSampleMs) / 1000.0)
                lastSampleMs = now
                val t = (now - t0) / 1000.0

                val accelWave = max(0.0, sin(t * 0.35)).pow(2.0)
                val rpm = (750 + 40 * sin(t * 2.2) + 3400 * accelWave).roundToInt()
                    .coerceIn(0, SwiftSpecs.MAX_RPM)
                val throttle = (12.0 + 62.0 * accelWave + 2.0 * sin(t * 1.3)).coerceIn(0.0, 100.0)
                val speed = (65.0 * accelWave).coerceAtLeast(0.0)
                val coolant = (86 + 3 * sin(t * 0.08)).roundToInt()
                val engTemp = (92 + 4 * sin(t * 0.09)).roundToInt()
                val fuelLh = estimateSwiftFuelLh(rpm, throttle)

                tripDistanceFallbackKm += (speed / 3600.0) * dtSec
                tripFuelLiters += (fuelLh / 3600.0) * dtSec

                val rawU16 = (rpm / calibration.scale).roundToInt().coerceIn(0, 65535)
                val simBytes = MutableList(32) { 0xFF }
                simBytes[15] = 0x02
                simBytes[17] = (engTemp + 40).coerceIn(0, 254)
                simBytes[18] = (coolant + 40).coerceIn(0, 254)
                simBytes[21] = (coolant - 12 + 40).coerceIn(0, 254)
                simBytes[23] = (rawU16 shr 8) and 0xFF
                simBytes[24] = rawU16 and 0xFF
                simBytes[27] = (calibration.throttleIdleBaseline + (throttle * 0.85)).roundToInt().coerceIn(0, 254)

                publishMetrics(
                    connState = ConnectionState.DEMO,
                    statusMsg = "Demo Mode — 2022 Swift 1.2",
                    deviceName = "SIMULATED OBDII",
                    protocolLabel = "DEMO KWP2000-CAN",
                    vin = "MBHCZC63S00DEMO01",
                    ecuSw = "Hattori Bosch.GS_248_0187.Switch",
                    dtcCount = 0,
                    voltage = 13.7,
                    rpm = rpm,
                    rawRpm = rawU16,
                    coolantC = coolant,
                    engineTempC = engTemp,
                    tempLabel = "Demo ECU",
                    throttlePct = throttle,
                    throttleLabel = "Demo TPS",
                    fuelLh = fuelLh,
                    fuelLabel = "K12M Model",
                    speedKmh = speed,
                    speedLabel = "SIM",
                    tripDistKm = tripDistanceFallbackKm,
                    latencyMs = 12,
                    kwpBytes = simBytes
                )
                delay(33L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBluetooth(adapter: BluetoothAdapter, device: BluetoothDevice) {
        disconnect()
        val devName = device.name ?: device.address
        workerJob = scope.launch(Dispatchers.IO) {
            _state.value = _state.value.copy(
                connectionState = ConnectionState.CONNECTING,
                statusMessage = "Connecting to $devName...",
                deviceName = devName
            )
            try {
                try {
                    adapter.cancelDiscovery()
                } catch (_: Exception) {
                }

                val socket = openRfcommSocket(device)
                activeSocket = socket
                val input = socket.inputStream
                val output = socket.outputStream

                _state.value = _state.value.copy(statusMessage = "Initializing ELM327...")
                delay(200L)

                val atz = sendCommand(input, output, "ATZ", 3000L)
                if (!atz.uppercase().contains("ELM") &&
                    !atz.uppercase().contains("OBD") &&
                    !atz.uppercase().contains("STN") &&
                    !atz.uppercase().contains("OK")
                ) {
                    throw IOException("Unexpected ELM327 response: $atz")
                }

                sendCommand(input, output, "ATE0", 800L)
                sendCommand(input, output, "ATL0", 800L)
                sendCommand(input, output, "ATS0", 800L)
                sendCommand(input, output, "ATAL", 800L)
                sendCommand(input, output, "ATAT2", 800L)
                var voltage = parseVoltage(sendCommand(input, output, "ATRV", 1000L))

                // 1. Check standard OBD-II Mode 01 (ATSP0 -> 0100)
                _state.value = _state.value.copy(statusMessage = "Probing OBD-II Mode 01...")
                sendCommand(input, output, "ATH0", 800L)
                sendCommand(input, output, "ATSP0", 800L)
                val pid00 = sendCommand(input, output, "0100", 4500L)

                if (pid00.replace(" ", "").uppercase().contains("4100")) {
                    streamStandardObd(input, output, devName, voltage)
                } else {
                    // 2. Fallback: 2022 Suzuki Swift 1.2 KWP2000-over-CAN (7E0 -> 7E8, Protocol 6)
                    _state.value = _state.value.copy(statusMessage = "Switching to Suzuki KWP2000-CAN...")
                    streamSuzukiKwp2000(input, output, devName, voltage)
                }
            } catch (e: Exception) {
                if (isActive) {
                    _state.value = _state.value.copy(
                        connectionState = ConnectionState.ERROR,
                        statusMessage = e.message ?: "Bluetooth connection failed",
                        sampleHz = 0.0
                    )
                }
            } finally {
                closeSocketQuietly()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        return try {
            val secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
            secure.connect()
            secure
        } catch (_: Exception) {
            val insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            insecure.connect()
            insecure
        }
    }

    private suspend fun streamSuzukiKwp2000(
        input: InputStream,
        output: OutputStream,
        devName: String,
        initialVoltage: Double?
    ) {
        sendCommand(input, output, "ATH1", 800L)
        sendCommand(input, output, "ATSP6", 800L)
        sendCommand(input, output, "ATCAF1", 800L)
        sendCommand(input, output, "ATSH7E0", 800L)
        sendCommand(input, output, "ATCRA7E8", 800L)
        // Use 200ms (0x32 * 4ms) for discovery instead of ATSTFF (1020ms!)
        sendCommand(input, output, "ATST32", 800L)
        sendCommand(input, output, "ATAT2", 800L)

        val tp = parseIsoTpCan(sendLines(input, output, "3E", 1500L))
        val vinBytes = parseIsoTpCan(sendLines(input, output, "1A90", 2000L))

        val kwpOk = (tp != null && tp.isNotEmpty() && tp[0] == 0x7E) ||
            (vinBytes != null && vinBytes.size >= 2 && vinBytes[0] == 0x5A && vinBytes[1] == 0x90)
        if (!kwpOk) {
            val vStr = initialVoltage?.let { "%.1fV".format(it) } ?: "--V"
            throw IOException("Adapter OK ($vStr), ECU silent — turn ignition ON or start engine")
        }

        val vin = if (vinBytes != null && vinBytes.size > 2 && vinBytes[0] == 0x5A && vinBytes[1] == 0x90) {
            vinBytes.drop(2).filter { it in 32..126 }.map { it.toChar() }.joinToString("").trim()
        } else ""

        delay(30L)
        val d0 = parseIsoTpCan(sendLines(input, output, "21D0", 1500L))
        val ecuSw = if (d0 != null && d0.size > 2 && d0[0] == 0x61 && d0[1] == 0xD0) {
            d0.drop(2).map { if (it in 32..126) it.toChar() else ' ' }
                .joinToString("").replace(Regex("\\s+"), " ").trim()
        } else "Suzuki Bosch ME17.9.61"

        delay(30L)
        val dtcBytes = parseIsoTpCan(sendLines(input, output, "1800FF00", 1500L))
        val dtcCount = if (dtcBytes != null && dtcBytes.size >= 2 && dtcBytes[0] == 0x58) {
            dtcBytes[1]
        } else null

        // Low-latency tuning: probe baseline 2100 frame count, tighten ATST to 80ms (0x14),
        // and test expected-frame-count suffix (e.g. "21005") so ELM327 returns '>' immediately
        // after the last CAN frame instead of waiting out the bus timeout.
        val probeLines = sendLines(input, output, "2100", 1000L)
        val baselineFrameCount = countRxFrames(probeLines, "7E8")
        sendCommand(input, output, "ATST14", 600L)

        var livePollCmd = "2100"
        if (baselineFrameCount in 1..9) {
            val fastCmd = "2100$baselineFrameCount"
            val fastPayload = parseIsoTpCan(sendLines(input, output, fastCmd, 600L))
            if (fastPayload != null && fastPayload.size >= 30 && fastPayload[0] == 0x61 && fastPayload[1] == 0x00) {
                livePollCmd = fastCmd
            }
        }

        var voltage = initialVoltage
        var lastVoltMs = System.currentTimeMillis()
        var consecutiveMisses = 0
        var relaxedTimeout = false
        lastSampleMs = System.currentTimeMillis()

        while (workerJob?.isActive == true) {
            val cycleStart = System.currentTimeMillis()
            if (cycleStart - lastVoltMs >= 5000L) {
                parseVoltage(sendCommand(input, output, "ATRV", 400L))?.let { voltage = it }
                lastVoltMs = cycleStart
            }

            val pollStart = System.currentTimeMillis()
            val payload = parseIsoTpCan(sendLines(input, output, livePollCmd, 550L))
            val now = System.currentTimeMillis()
            val rttMs = (now - pollStart).toInt().coerceAtLeast(1)

            if (payload != null && payload.size >= 30 && payload[0] == 0x61 && payload[1] == 0x00) {
                consecutiveMisses = 0
                val body = payload.drop(2)
                val dtSec = max(0.015, (now - lastSampleMs) / 1000.0)
                lastSampleMs = now

                val cal = calibration
                val rawRpm = if (body.size > cal.byteIndex + cal.widthBytes - 1) {
                    if (cal.widthBytes == 2) {
                        (body[cal.byteIndex] shl 8) or body[cal.byteIndex + 1]
                    } else {
                        body[cal.byteIndex]
                    }
                } else 0

                val rpm = (rawRpm * cal.scale).roundToInt().coerceIn(0, SwiftSpecs.MAX_RPM)

                // Direct ECU temperature channels observed on Suzuki Bosch ME17.9.61 21 00
                val coolantC = if (body.size > 18 && body[18] != 0xFF) body[18] - 40 else null
                val engineTempC = if (body.size > 17 && body[17] != 0xFF) body[17] - 40 else coolantC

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
                    statusMsg = "KWP2000-CAN (${livePollCmd})",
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
                    tempLabel = "ECU 21 00 (B18/B17)",
                    throttlePct = throttlePct,
                    throttleLabel = "KWP B${cal.throttleByteIndex}",
                    fuelLh = fuelLh,
                    fuelLabel = "K12M Model",
                    speedKmh = gpsSpeed,
                    speedLabel = if (gpsTracker.gpsActive.value) "GPS" else "WAIT",
                    tripDistKm = gpsDist,
                    latencyMs = rttMs,
                    kwpBytes = body
                )
            } else {
                consecutiveMisses++
                if (livePollCmd != "2100" && consecutiveMisses == 2) {
                    livePollCmd = "2100"
                } else if (!relaxedTimeout && consecutiveMisses == 4) {
                    relaxedTimeout = true
                    sendCommand(input, output, "ATST28", 500L)
                }
                if (consecutiveMisses >= 10) {
                    throw IOException("Lost ECU 21 00 stream (ignition off or out of range)")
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
        val proto = sendCommand(input, output, "ATDP", 1000L)
        sendCommand(input, output, "ATAT2", 600L)
        sendCommand(input, output, "ATST14", 600L)

        // Probe single-frame response count hint ("010C1") for instant ELM327 turnaround
        val fastProbe = parseObdPid(sendLines(input, output, "010C1", 500L), "41", "0C")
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
        lastSampleMs = System.currentTimeMillis()

        while (workerJob?.isActive == true) {
            val pollStart = System.currentTimeMillis()
            val rpmB = parseObdPid(sendLines(input, output, "010C$frameHint", 450L), "41", "0C")
            val rpm = if (rpmB != null && rpmB.size >= 2) ((rpmB[0] shl 8) or rpmB[1]) / 4 else _state.value.rpm

            // Interleave secondary PIDs so RPM updates every single cycle with minimal delay
            if (cycle % 2 == 0) {
                if (tpsMisses < 3) {
                    val tpsB = parseObdPid(sendLines(input, output, "0111$frameHint", 350L), "41", "11")
                    if (tpsB != null && tpsB.isNotEmpty()) {
                        throttlePct = tpsB[0] * 100.0 / 255.0
                        tpsMisses = 0
                    } else {
                        tpsMisses++
                    }
                }
            } else if (cycle % 4 == 1) {
                if (spdMisses < 3) {
                    val spdB = parseObdPid(sendLines(input, output, "010D$frameHint", 350L), "41", "0D")
                    if (spdB != null && spdB.isNotEmpty()) {
                        obdSpeed = spdB[0].toDouble()
                        spdMisses = 0
                    } else {
                        spdMisses++
                    }
                }
            } else {
                if (mafMisses < 3) {
                    val mafB = parseObdPid(sendLines(input, output, "0110$frameHint", 350L), "41", "10")
                    if (mafB != null && mafB.size >= 2) {
                        mafGs = ((mafB[0] shl 8) or mafB[1]) / 100.0
                        mafMisses = 0
                    } else {
                        mafMisses++
                    }
                }
            }

            // Stagger slow thermal/voltage sensors (one every 2.5s) to prevent latency spikes
            val now = System.currentTimeMillis()
            if (now - lastSlowMs >= 2500L) {
                when (slowIndex % 4) {
                    0 -> parseVoltage(sendCommand(input, output, "ATRV", 350L))?.let { voltage = it }
                    1 -> parseObdPid(sendLines(input, output, "0105$frameHint", 350L), "41", "05")
                        ?.firstOrNull()?.let { coolantC = it - 40 }
                    2 -> if (oilMisses < 3) {
                        val oil = parseObdPid(sendLines(input, output, "015C$frameHint", 350L), "41", "5C")
                            ?.firstOrNull()?.let { it - 40 }
                        if (oil != null) {
                            engineTempC = oil
                            oilMisses = 0
                        } else {
                            oilMisses++
                        }
                    }
                    3 -> if (oilMisses >= 3 && iatMisses < 3) {
                        val iat = parseObdPid(sendLines(input, output, "010F$frameHint", 350L), "41", "0F")
                            ?.firstOrNull()?.let { it - 40 }
                        if (iat != null) {
                            engineTempC = iat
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
            val dtSec = max(0.015, (endMs - lastSampleMs) / 1000.0)
            lastSampleMs = endMs
            val rttMs = (endMs - pollStart).toInt().coerceAtLeast(1)
            cycle++

            // Petrol stoichiometric: fuel (L/h) = (MAF g/s / 14.7 / 745 g/L) * 3600 = MAF * 0.3285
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
                fuelLabel = if (mafGs != null) "OBD MAF 0110" else "K12M Model",
                speedKmh = speedKmh,
                speedLabel = if (obdSpeed != null) "OBD" else "GPS",
                tripDistKm = if (obdSpeed != null) tripDistanceFallbackKm else gpsTracker.tripDistanceKm.value,
                latencyMs = rttMs,
                kwpBytes = emptyList()
            )
        }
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
        latencyMs: Int,
        kwpBytes: List<Int>
    ) {
        if (rpm > 0) {
            peakRpm = max(peakRpm, rpm)
            minRpm = min(minRpm, rpm)
        }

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
            tripAvgL100km = avgL100,
            tripAvgKmPerL = avgKmL,
            sampleHz = hz,
            latencyMs = latencyMs,
            kwpBytes = kwpBytes,
            calibration = calibration
        )
    }

    private fun sendLines(input: InputStream, output: OutputStream, cmd: String, timeoutMs: Long): List<String> {
        val drainBuf = ByteArray(256)
        while (true) {
            val avail = input.available()
            if (avail <= 0) break
            input.read(drainBuf, 0, min(avail, drainBuf.size))
        }
        output.write((cmd.trim() + "\r").toByteArray(Charsets.US_ASCII))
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
                Thread.sleep(1L)
            }
        }
        val lines = sb.toString()
            .replace('\r', '\n')
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != ">" }
        return if (lines.isNotEmpty() && lines[0].equals(cmd.trim(), ignoreCase = true)) {
            lines.drop(1)
        } else lines
    }

    private fun countRxFrames(lines: List<String>, rxId: String = "7E8"): Int {
        var count = 0
        for (line in lines) {
            if (line.replace(" ", "").uppercase().startsWith(rxId)) {
                count++
            }
        }
        return count
    }

    private fun sendCommand(input: InputStream, output: OutputStream, cmd: String, timeoutMs: Long): String {
        return sendLines(input, output, cmd, timeoutMs).joinToString(" | ")
    }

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
        val first = frames[0]
        val pci = first[0].toInt() and 0xF0
        if (pci == 0x00) {
            val len = first[0].toInt() and 0x0F
            return first.drop(1).take(len).map { it.toInt() and 0xFF }
        }
        if (pci == 0x10 && first.size >= 2) {
            val totalLen = ((first[0].toInt() and 0x0F) shl 8) or (first[1].toInt() and 0xFF)
            val out = mutableListOf<Int>()
            first.drop(2).forEach { out.add(it.toInt() and 0xFF) }
            for (i in 1 until frames.size) {
                val f = frames[i]
                if ((f[0].toInt() and 0xF0) == 0x20) {
                    f.drop(1).forEach { out.add(it.toInt() and 0xFF) }
                }
            }
            return out.take(totalLen)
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
        val m = Regex("(\\d+(?:\\.\\d+)?)").find(raw)
        return m?.groupValues?.get(1)?.toDoubleOrNull()
    }

    private fun closeSocketQuietly() {
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
    }
}
