package com.swift.obd

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Tracks real-time vehicle speed (km/h) and cumulative trip distance (km)
 * using Android GPS_PROVIDER with an API 31+ FUSED_PROVIDER fallback so speed
 * acquires reliably even when cold-starting GPS inside a car cabin.
 */
class GpsSpeedTracker(context: Context) {
    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val _speedKmh = MutableStateFlow(0.0)
    val speedKmh: StateFlow<Double> = _speedKmh

    private val _tripDistanceKm = MutableStateFlow(0.0)
    val tripDistanceKm: StateFlow<Double> = _tripDistanceKm

    private val _gpsActive = MutableStateFlow(false)
    val gpsActive: StateFlow<Boolean> = _gpsActive

    private var lastLocation: Location? = null
    private var lastGpsFixMs = 0L
    private var running = false

    private val gpsListener = LocationListener { location ->
        lastGpsFixMs = System.currentTimeMillis()
        handleLocation(location)
    }

    private val fusedListener = LocationListener { location ->
        // Prefer direct GPS fixes whenever we have received one within the last 3 seconds
        if (System.currentTimeMillis() - lastGpsFixMs > 3000L) {
            handleLocation(location)
        }
    }

    private fun handleLocation(location: Location) {
        _gpsActive.value = true
        val prev = lastLocation
        val dtSec = if (prev != null) (location.time - prev.time) / 1000.0 else 0.0
        val rawSpeedMs = when {
            location.hasSpeed() -> location.speed.toDouble()
            prev != null && dtSec in 0.4..10.0 && location.accuracy <= 30f -> {
                prev.distanceTo(location).toDouble() / dtSec
            }
            else -> 0.0
        }
        val kmh = (rawSpeedMs * 3.6).let { if (it < 1.5 || it > 260.0) 0.0 else it }
        _speedKmh.value = kmh

        if (prev != null && location.accuracy <= 45f) {
            val deltaM = prev.distanceTo(location).toDouble()
            // Guard against GPS jitter while parked or giant teleports
            if (deltaM in 2.0..500.0 && kmh >= 2.0) {
                _tripDistanceKm.value += deltaM / 1000.0
            }
        }
        lastLocation = location
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        var startedAny = false
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    200L,
                    0f,
                    gpsListener,
                    Looper.getMainLooper()
                )
                startedAny = true
            }
        } catch (_: SecurityException) {
            _gpsActive.value = false
            return
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                if (locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
                    locationManager.requestLocationUpdates(
                        LocationManager.FUSED_PROVIDER,
                        500L,
                        0f,
                        fusedListener,
                        Looper.getMainLooper()
                    )
                    startedAny = true
                }
            } catch (_: Exception) {
            }
        }
        running = startedAny
        if (!startedAny) _gpsActive.value = false
    }

    fun stop() {
        if (!running) return
        try {
            locationManager.removeUpdates(gpsListener)
        } catch (_: Exception) {
        }
        try {
            locationManager.removeUpdates(fusedListener)
        } catch (_: Exception) {
        }
        running = false
        _gpsActive.value = false
    }

    fun resetTripDistance() {
        _tripDistanceKm.value = 0.0
        lastLocation = null
    }
}
