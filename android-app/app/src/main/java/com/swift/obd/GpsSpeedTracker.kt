package com.swift.obd

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Tracks real-time vehicle speed (km/h) and cumulative trip distance (km)
 * using the Android phone's built-in GPS so fuel economy (L/100km & km/L)
 * works accurately even when KWP2000 21 00 truncates vehicle speed bytes.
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
    private var running = false

    private val listener = LocationListener { location ->
        _gpsActive.value = true
        val speedMs = if (location.hasSpeed()) location.speed.toDouble() else 0.0
        val kmh = (speedMs * 3.6).let { if (it < 1.5) 0.0 else it }
        _speedKmh.value = kmh

        val prev = lastLocation
        if (prev != null && location.accuracy <= 40f) {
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
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    200L,
                    0f,
                    listener,
                    Looper.getMainLooper()
                )
                running = true
            }
        } catch (_: SecurityException) {
            _gpsActive.value = false
        } catch (_: Exception) {
            _gpsActive.value = false
        }
    }

    fun stop() {
        if (!running) return
        try {
            locationManager.removeUpdates(listener)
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
