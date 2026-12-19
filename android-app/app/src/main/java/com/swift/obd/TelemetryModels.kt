package com.swift.obd

object SwiftSpecs {
    const val MAX_RPM = 8000
    const val IDLE_MIN_RPM = 650
    const val IDLE_MAX_RPM = 800
    const val SHIFT_WARN_RPM = 5200
    const val REDLINE_RPM = 6000
    const val REV_LIMIT_RPM = 6200
    const val DISPLACEMENT_L = 1.197 // Suzuki K12M 1.2L 4-cyl petrol
    const val IDLE_FUEL_L_PER_H = 0.60
}

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    RECONNECTING,
    LIVE_OBD,
    LIVE_KWP2000,
    ERROR
}

data class RpmCalibration(
    val byteIndex: Int = 23,
    val widthBytes: Int = 2,
    val scale: Double = 0.4375, // Maps Swift 1.2 warm idle raw ~1716 -> ~751 RPM
    val throttleByteIndex: Int = 27,
    val throttleIdleBaseline: Int = 143,
    // Suzuki Bosch ME17.9.61 21 00 thermal channel mapping:
    // B18 often tracks battery/load (~118 -> 78C cold); B21 & B17 track actual thermal channels,
    // and Bosch ME17 native internal temps can use 0.75*A - 48 or A - 40.
    val coolantByteIndex: Int = 21,
    val engineTempByteIndex: Int = 17,
    val tempUseBoschScale: Boolean = true // true: 0.75*A - 48 (Bosch ME17 native), false: A - 40 (OBD)
) {
    fun decodeTempByte(raw: Int): Int? {
        if (raw <= 0 || raw >= 0xFE) return null
        val c = if (tempUseBoschScale) {
            kotlin.math.round(raw * 0.75 - 48.0).toInt()
        } else {
            raw - 40
        }
        return if (c in -30..150) c else null
    }
}

data class PairedBtDevice(
    val name: String,
    val address: String
)

data class TelemetryState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val statusMessage: String = "Tap Bluetooth to connect to OBDII",
    val deviceName: String = "",
    val protocolLabel: String = "--",
    val vin: String = "",
    val ecuSoftware: String = "",
    val dtcCount: Int? = null,
    val voltage: Double? = null,

    // Core requested telemetry
    val rpm: Int = 0,
    val peakRpm: Int = 0,
    val minRpm: Int = 0,
    val rawRpmValue: Int? = null,

    val coolantTempC: Int? = null,
    val engineTempC: Int? = null,
    val tempSourceLabel: String = "--",

    val throttlePct: Double? = null,
    val throttleSourceLabel: String = "--",

    val fuelConsumptionLh: Double? = null,   // Instantaneous L/h
    val fuelSourceLabel: String = "--",

    val speedKmh: Double = 0.0,
    val speedSourceLabel: String = "GPS",

    val fuelEconomyL100km: Double? = null,   // Instantaneous L/100km (null when stationary)
    val fuelEconomyKmPerL: Double? = null,   // Instantaneous km/L (null when stationary)

    // Trip computer aggregates
    val tripDistanceKm: Double = 0.0,
    val tripFuelLiters: Double = 0.0,
    val tripDurationSec: Long = 0L,
    val tripIdleSec: Long = 0L,
    val tripAvgL100km: Double? = null,
    val tripAvgKmPerL: Double? = null,

    val sampleHz: Double = 0.0,
    val latencyMs: Int = 0,
    val kwpBytes: List<Int> = emptyList(),
    val calibration: RpmCalibration = RpmCalibration()
) {
    /** Instantaneous fuel burn rate in mL/s (1 L/h = 1000 mL / 3600 s = 1/3.6 mL/s). */
    val fuelConsumptionMlPerSec: Double?
        get() = fuelConsumptionLh?.let { it / 3.6 }

    /** Cumulative gasoline consumed in mL. */
    val tripFuelMl: Double
        get() = tripFuelLiters * 1000.0
}
