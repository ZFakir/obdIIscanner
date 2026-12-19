package com.swift.obd

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

data class TripRecord(
    val id: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationSec: Long,
    val idleTimeSec: Long,
    val distanceKm: Double,
    val fuelUsedMl: Double,
    val fuelCostZar: Double,
    val fuelPriceZarPerL: Double,
    val avgL100km: Double?,
    val avgKmPerL: Double?,
    val avgSpeedKmh: Double,
    val maxSpeedKmh: Double,
    val avgRpm: Int,
    val peakRpm: Int,
    val maxCoolantTempC: Int?,
    val maxEngineTempC: Int?,
    val avgThrottlePct: Double,
    val rpmSparkline: List<Int>,
    val speedSparkline: List<Int>,
    val note: String = ""
)

/**
 * Crash-safe JSON persistence for driving history logs, fuel consumption, costs, durations,
 * and trip telemetry profiles.
 */
class TripHistoryRepository(context: Context) {
    private val historyFile = File(context.filesDir, "trip_history.json")
    private val activeBackupFile = File(context.filesDir, "active_trip_backup.json")
    private val lock = Any()

    private val _trips = MutableStateFlow<List<TripRecord>>(emptyList())
    val trips: StateFlow<List<TripRecord>> = _trips.asStateFlow()

    // Active live trip accumulator
    private var activeId: String? = null
    private var startTimeMs: Long = 0L
    private var lastUpdateMs: Long = 0L
    private var lastCheckpointMs: Long = 0L
    private var durationSecAcc: Double = 0.0
    private var idleSecAcc: Double = 0.0
    private var distanceKmAcc: Double = 0.0
    private var fuelUsedMlAcc: Double = 0.0
    private var lastFuelPriceZar: Double = 26.35
    private var speedSum: Double = 0.0
    private var speedSamples: Long = 0L
    private var maxSpeedKmh: Double = 0.0
    private var rpmSum: Long = 0L
    private var rpmSamples: Long = 0L
    private var peakRpm: Int = 0
    private var maxCoolantC: Int? = null
    private var maxEngineC: Int? = null
    private var throttleSum: Double = 0.0
    private var throttleSamples: Long = 0L
    private val rawRpmPoints = mutableListOf<Int>()
    private val rawSpeedPoints = mutableListOf<Int>()
    private var lastSparkSampleMs: Long = 0L

    init {
        loadFromDisk()
        recoverInterruptedTrip()
    }

    fun recordLiveSample(
        rpm: Int,
        speedKmh: Double,
        throttlePct: Double?,
        fuelLh: Double,
        coolantC: Int?,
        engineTempC: Int?,
        dtSec: Double,
        tripDistKm: Double,
        fuelPriceZarPerL: Double
    ): Pair<Long, Long> {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            // Start trip once engine is actually running or car is moving
            if (activeId == null) {
                if (rpm < 250 && speedKmh < 2.0) {
                    return Pair(0L, 0L)
                }
                activeId = UUID.randomUUID().toString()
                startTimeMs = now
                lastUpdateMs = now
                lastCheckpointMs = now
                lastSparkSampleMs = 0L
            }

            val clampedDt = dtSec.coerceIn(0.0, 2.0)
            durationSecAcc += clampedDt
            if (rpm >= 250 && speedKmh < 3.0) {
                idleSecAcc += clampedDt
            }
            distanceKmAcc = max(distanceKmAcc, tripDistKm)
            fuelUsedMlAcc += (fuelLh / 3.6) * clampedDt
            lastFuelPriceZar = fuelPriceZarPerL
            lastUpdateMs = now

            if (rpm > 0) {
                rpmSum += rpm.toLong()
                rpmSamples++
                if (rpm > peakRpm) peakRpm = rpm
            }
            if (speedKmh >= 0.0) {
                speedSum += speedKmh
                speedSamples++
                if (speedKmh > maxSpeedKmh) maxSpeedKmh = speedKmh
            }
            if (throttlePct != null) {
                throttleSum += throttlePct
                throttleSamples++
            }
            if (coolantC != null) {
                maxCoolantC = maxCoolantC?.let { max(it, coolantC) } ?: coolantC
            }
            if (engineTempC != null) {
                maxEngineC = maxEngineC?.let { max(it, engineTempC) } ?: engineTempC
            }

            // Capture sparkline point every ~2 seconds
            if (now - lastSparkSampleMs >= 2000L) {
                rawRpmPoints.add(rpm)
                rawSpeedPoints.add(speedKmh.roundToInt())
                lastSparkSampleMs = now
                // Keep memory bounded on multi-hour drives by compacting
                if (rawRpmPoints.size > 360) {
                    compactList(rawRpmPoints)
                    compactList(rawSpeedPoints)
                }
            }

            // Periodic crash-safe checkpoint every 30s
            if (now - lastCheckpointMs >= 30_000L) {
                buildCurrentRecordLocked()?.let { saveBackupLocked(it) }
                lastCheckpointMs = now
            }

            return Pair(durationSecAcc.toLong(), idleSecAcc.toLong())
        }
    }

    fun resetActiveFuelCounter() {
        synchronized(lock) {
            fuelUsedMlAcc = 0.0
        }
    }

    fun finalizeActiveTripIfMeaningful(): TripRecord? {
        synchronized(lock) {
            val rec = buildCurrentRecordLocked()
            clearActiveLocked()
            activeBackupFile.delete()
            if (rec != null && (rec.durationSec >= 10L || rec.distanceKm >= 0.03 || rec.fuelUsedMl >= 2.0)) {
                val updated = listOf(rec) + _trips.value
                _trips.value = updated
                saveHistoryLocked(updated)
                return rec
            }
            return null
        }
    }

    fun updateTripNote(tripId: String, note: String) {
        synchronized(lock) {
            val updated = _trips.value.map {
                if (it.id == tripId) it.copy(note = note.trim()) else it
            }
            _trips.value = updated
            saveHistoryLocked(updated)
        }
    }

    fun deleteTrip(tripId: String) {
        synchronized(lock) {
            val updated = _trips.value.filterNot { it.id == tripId }
            _trips.value = updated
            saveHistoryLocked(updated)
        }
    }

    fun clearAllTrips() {
        synchronized(lock) {
            _trips.value = emptyList()
            saveHistoryLocked(emptyList())
        }
    }

    private fun buildCurrentRecordLocked(): TripRecord? {
        val id = activeId ?: return null
        val dur = durationSecAcc.toLong().coerceAtLeast(1L)
        val idle = idleSecAcc.toLong().coerceIn(0L, dur)
        val fuelL = fuelUsedMlAcc / 1000.0
        val cost = fuelL * lastFuelPriceZar
        val avgL100 = if (distanceKmAcc >= 0.05 && fuelL > 0.001) {
            ((fuelL / distanceKmAcc) * 100.0).coerceIn(1.0, 50.0)
        } else null
        val avgKmL = if (distanceKmAcc >= 0.05 && fuelL > 0.001) {
            (distanceKmAcc / fuelL).coerceIn(2.0, 45.0)
        } else null
        val avgSpd = if (speedSamples > 0) speedSum / speedSamples else 0.0
        val avgRpm = if (rpmSamples > 0) (rpmSum / rpmSamples).toInt() else 0
        val avgTps = if (throttleSamples > 0) throttleSum / throttleSamples else 0.0

        return TripRecord(
            id = id,
            startTimeMs = startTimeMs,
            endTimeMs = lastUpdateMs.coerceAtLeast(startTimeMs),
            durationSec = dur,
            idleTimeSec = idle,
            distanceKm = distanceKmAcc,
            fuelUsedMl = fuelUsedMlAcc,
            fuelCostZar = cost,
            fuelPriceZarPerL = lastFuelPriceZar,
            avgL100km = avgL100,
            avgKmPerL = avgKmL,
            avgSpeedKmh = avgSpd,
            maxSpeedKmh = maxSpeedKmh,
            avgRpm = avgRpm,
            peakRpm = peakRpm,
            maxCoolantTempC = maxCoolantC,
            maxEngineTempC = maxEngineC,
            avgThrottlePct = avgTps,
            rpmSparkline = downsample(rawRpmPoints, 36),
            speedSparkline = downsample(rawSpeedPoints, 36),
            note = ""
        )
    }

    private fun clearActiveLocked() {
        activeId = null
        startTimeMs = 0L
        lastUpdateMs = 0L
        lastCheckpointMs = 0L
        durationSecAcc = 0.0
        idleSecAcc = 0.0
        distanceKmAcc = 0.0
        fuelUsedMlAcc = 0.0
        speedSum = 0.0
        speedSamples = 0L
        maxSpeedKmh = 0.0
        rpmSum = 0L
        rpmSamples = 0L
        peakRpm = 0
        maxCoolantC = null
        maxEngineC = null
        throttleSum = 0.0
        throttleSamples = 0L
        rawRpmPoints.clear()
        rawSpeedPoints.clear()
        lastSparkSampleMs = 0L
    }

    private fun compactList(list: MutableList<Int>) {
        val compacted = mutableListOf<Int>()
        var i = 0
        while (i < list.size) {
            val a = list[i]
            val b = if (i + 1 < list.size) list[i + 1] else a
            compacted.add((a + b) / 2)
            i += 2
        }
        list.clear()
        list.addAll(compacted)
    }

    private fun downsample(src: List<Int>, maxPoints: Int): List<Int> {
        if (src.size <= maxPoints) return src.toList()
        val out = ArrayList<Int>(maxPoints)
        val step = (src.size - 1).toDouble() / (maxPoints - 1).toDouble()
        for (i in 0 until maxPoints) {
            val idx = (i * step).roundToInt().coerceIn(0, src.lastIndex)
            out.add(src[idx])
        }
        return out
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            if (!historyFile.exists()) return
            try {
                val arr = JSONArray(historyFile.readText(Charsets.UTF_8))
                val list = mutableListOf<TripRecord>()
                for (i in 0 until arr.length()) {
                    fromJson(arr.getJSONObject(i))?.let { list.add(it) }
                }
                _trips.value = list.sortedByDescending { it.startTimeMs }
            } catch (_: Exception) {
            }
        }
    }

    private fun recoverInterruptedTrip() {
        synchronized(lock) {
            if (!activeBackupFile.exists()) return
            try {
                val rec = fromJson(JSONObject(activeBackupFile.readText(Charsets.UTF_8)))
                activeBackupFile.delete()
                if (rec != null && (rec.durationSec >= 10L || rec.distanceKm >= 0.03 || rec.fuelUsedMl >= 2.0)) {
                    if (_trips.value.none { it.id == rec.id }) {
                        val updated = (listOf(rec) + _trips.value).sortedByDescending { it.startTimeMs }
                        _trips.value = updated
                        saveHistoryLocked(updated)
                    }
                }
            } catch (_: Exception) {
                activeBackupFile.delete()
            }
        }
    }

    private fun saveHistoryLocked(list: List<TripRecord>) {
        try {
            val arr = JSONArray()
            list.forEach { arr.put(toJson(it)) }
            historyFile.writeText(arr.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun saveBackupLocked(rec: TripRecord) {
        try {
            activeBackupFile.writeText(toJson(rec).toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun toJson(r: TripRecord): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("startTimeMs", r.startTimeMs)
        put("endTimeMs", r.endTimeMs)
        put("durationSec", r.durationSec)
        put("idleTimeSec", r.idleTimeSec)
        put("distanceKm", r.distanceKm)
        put("fuelUsedMl", r.fuelUsedMl)
        put("fuelCostZar", r.fuelCostZar)
        put("fuelPriceZarPerL", r.fuelPriceZarPerL)
        if (r.avgL100km != null) put("avgL100km", r.avgL100km) else put("avgL100km", JSONObject.NULL)
        if (r.avgKmPerL != null) put("avgKmPerL", r.avgKmPerL) else put("avgKmPerL", JSONObject.NULL)
        put("avgSpeedKmh", r.avgSpeedKmh)
        put("maxSpeedKmh", r.maxSpeedKmh)
        put("avgRpm", r.avgRpm)
        put("peakRpm", r.peakRpm)
        if (r.maxCoolantTempC != null) put("maxCoolantTempC", r.maxCoolantTempC) else put("maxCoolantTempC", JSONObject.NULL)
        if (r.maxEngineTempC != null) put("maxEngineTempC", r.maxEngineTempC) else put("maxEngineTempC", JSONObject.NULL)
        put("avgThrottlePct", r.avgThrottlePct)
        put("rpmSparkline", JSONArray(r.rpmSparkline))
        put("speedSparkline", JSONArray(r.speedSparkline))
        put("note", r.note)
    }

    private fun fromJson(o: JSONObject): TripRecord? = try {
        fun optIntList(key: String): List<Int> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            return List(arr.length()) { arr.optInt(it, 0) }
        }
        TripRecord(
            id = o.getString("id"),
            startTimeMs = o.getLong("startTimeMs"),
            endTimeMs = o.optLong("endTimeMs", o.getLong("startTimeMs")),
            durationSec = o.optLong("durationSec", 0L),
            idleTimeSec = o.optLong("idleTimeSec", 0L),
            distanceKm = o.optDouble("distanceKm", 0.0),
            fuelUsedMl = o.optDouble("fuelUsedMl", 0.0),
            fuelCostZar = o.optDouble("fuelCostZar", 0.0),
            fuelPriceZarPerL = o.optDouble("fuelPriceZarPerL", 26.35),
            avgL100km = if (o.isNull("avgL100km")) null else o.optDouble("avgL100km"),
            avgKmPerL = if (o.isNull("avgKmPerL")) null else o.optDouble("avgKmPerL"),
            avgSpeedKmh = o.optDouble("avgSpeedKmh", 0.0),
            maxSpeedKmh = o.optDouble("maxSpeedKmh", 0.0),
            avgRpm = o.optInt("avgRpm", 0),
            peakRpm = o.optInt("peakRpm", 0),
            maxCoolantTempC = if (o.isNull("maxCoolantTempC")) null else o.optInt("maxCoolantTempC"),
            maxEngineTempC = if (o.isNull("maxEngineTempC")) null else o.optInt("maxEngineTempC"),
            avgThrottlePct = o.optDouble("avgThrottlePct", 0.0),
            rpmSparkline = optIntList("rpmSparkline"),
            speedSparkline = optIntList("speedSparkline"),
            note = o.optString("note", "")
        )
    } catch (_: Exception) {
        null
    }
}
