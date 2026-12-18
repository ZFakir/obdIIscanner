package com.swift.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope

class MainActivity : ComponentActivity() {

    private lateinit var gpsTracker: GpsSpeedTracker
    private lateinit var obdClient: ObdElmClient
    private lateinit var fuelPriceRepo: FuelPriceRepository

    private val pairedDevicesState = mutableStateOf<List<PairedBtDevice>>(emptyList())
    private val preferKmPerLState = mutableStateOf(false)
    private var bluetoothAdapter: BluetoothAdapter? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPairedDevices()
        gpsTracker.start()
        autoConnectObdIfPaired()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep car HUD screen awake while driving and match dark binnacle bezel bars
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = 0xFF0A0C09.toInt()
            window.navigationBarColor = 0xFF0A0C09.toInt()
        }

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = btManager?.adapter

        gpsTracker = GpsSpeedTracker(this)
        val savedCal = loadSavedCalibration()
        preferKmPerLState.value = getPrefs().getBoolean("prefer_km_per_l", false)
        obdClient = ObdElmClient(lifecycleScope, gpsTracker, savedCal)
        fuelPriceRepo = FuelPriceRepository(this, lifecycleScope)
        fuelPriceRepo.startPeriodicSync()

        requestRequiredPermissions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val telemetry by obdClient.state.collectAsState()
                val fuelPrice by fuelPriceRepo.priceInfo.collectAsState()
                DashboardScreen(
                    state = telemetry,
                    fuelPrice = fuelPrice,
                    pairedDevices = pairedDevicesState.value,
                    preferKmPerL = preferKmPerLState.value,
                    onToggleEconomyUnit = {
                        val next = !preferKmPerLState.value
                        preferKmPerLState.value = next
                        getPrefs().edit().putBoolean("prefer_km_per_l", next).apply()
                    },
                    onRefreshDevices = { refreshPairedDevices() },
                    onConnectDevice = { dev -> connectToPairedAddress(dev.address) },
                    onStartDemo = { obdClient.startDemo() },
                    onDisconnect = { obdClient.disconnect() },
                    onResetFuel = { obdClient.resetFuelUsed() },
                    onResetTrip = { obdClient.resetTripAndPeaks() },
                    onRefreshFuelPrice = {
                        fuelPriceRepo.refreshNow { ok, info ->
                            runOnUiThread {
                                val msg = if (ok) {
                                    "Inland 93 ULP: R%.2f/L (%s)".format(info.zarPerLiter, info.effectiveDate)
                                } else {
                                    "Using cached 93 ULP: R%.2f/L".format(info.zarPerLiter)
                                }
                                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onUpdateCalibration = { cal ->
                        saveCalibration(cal)
                        obdClient.updateCalibration(cal)
                        Toast.makeText(
                            this,
                            "Saved Swift 1.2 RPM scale ×${"%.4f".format(cal.scale)}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        fuelPriceRepo.stop()
        obdClient.disconnect()
        gpsTracker.stop()
    }

    private fun getPrefs() = getSharedPreferences("swift_obd_prefs", Context.MODE_PRIVATE)

    private fun loadSavedCalibration(): RpmCalibration {
        val prefs = getPrefs()
        return RpmCalibration(
            byteIndex = prefs.getInt("rpm_idx", 23),
            widthBytes = prefs.getInt("rpm_width", 2),
            scale = prefs.getFloat("rpm_scale", 0.4375f).toDouble(),
            throttleByteIndex = prefs.getInt("tps_idx", 27),
            throttleIdleBaseline = prefs.getInt("tps_idle", 143)
        )
    }

    private fun saveCalibration(cal: RpmCalibration) {
        getPrefs().edit()
            .putInt("rpm_idx", cal.byteIndex)
            .putInt("rpm_width", cal.widthBytes)
            .putFloat("rpm_scale", cal.scale.toFloat())
            .putInt("tps_idx", cal.throttleByteIndex)
            .putInt("tps_idle", cal.throttleIdleBaseline)
            .apply()
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            refreshPairedDevices()
            gpsTracker.start()
            autoConnectObdIfPaired()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else true
    }

    @SuppressLint("MissingPermission")
    private fun refreshPairedDevices() {
        if (!hasBluetoothConnectPermission()) return
        val adapter = bluetoothAdapter ?: return
        val bonded = adapter.bondedDevices ?: emptySet()
        pairedDevicesState.value = bonded
            .map { PairedBtDevice(name = it.name ?: it.address, address = it.address) }
            .sortedByDescending {
                val u = it.name.uppercase()
                u.contains("OBD") || u.contains("ELM")
            }
    }

    @SuppressLint("MissingPermission")
    private fun autoConnectObdIfPaired() {
        val obdDev = pairedDevicesState.value.firstOrNull {
            val u = it.name.uppercase()
            u.contains("OBD") || u.contains("ELM")
        }
        if (obdDev != null) {
            connectToPairedAddress(obdDev.address)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToPairedAddress(address: String) {
        if (!hasBluetoothConnectPermission()) {
            requestRequiredPermissions()
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_SHORT).show()
            return
        }
        val device: BluetoothDevice? = adapter.bondedDevices?.firstOrNull { it.address == address }
        if (device == null) {
            Toast.makeText(this, "Device not paired", Toast.LENGTH_SHORT).show()
            return
        }
        gpsTracker.start()
        obdClient.connectBluetooth(adapter, device)
    }
}
