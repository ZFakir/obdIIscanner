package com.swift.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import java.io.File

class MainActivity : ComponentActivity() {

    private lateinit var gpsTracker: GpsSpeedTracker
    private lateinit var tripHistory: TripHistoryRepository
    private lateinit var diagLogger: DiagnosticLogger
    private lateinit var fuelPriceRepo: FuelPriceRepository
    private lateinit var updateManager: AppUpdateManager
    private lateinit var obdClient: ObdElmClient

    private val pairedDevicesState = mutableStateOf<List<PairedBtDevice>>(emptyList())
    private val preferKmPerLState = mutableStateOf(false)
    private val showHistoryState = mutableStateOf(false)
    private val autoLaunchEnabledState = mutableStateOf(true)
    private val autoLaunchTriggersState = mutableStateOf<List<String>>(emptyList())
    private val canDrawOverlaysState = mutableStateOf(false)
    private var pendingInstallAfterPermission = false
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
        tripHistory = TripHistoryRepository(this)
        diagLogger = DiagnosticLogger(this)
        fuelPriceRepo = FuelPriceRepository(this, lifecycleScope)
        fuelPriceRepo.startPeriodicSync()
        updateManager = AppUpdateManager(this, lifecycleScope)
        updateManager.checkIfDue()

        val savedCal = loadSavedCalibration()
        preferKmPerLState.value = getPrefs().getBoolean("prefer_km_per_l", false)
        autoLaunchEnabledState.value = AutoLaunchPreferences.isEnabled(this)
        autoLaunchTriggersState.value = AutoLaunchPreferences.getTriggers(this)
        canDrawOverlaysState.value = checkCanDrawOverlays()

        intent?.getStringExtra(BluetoothAutoLaunchReceiver.EXTRA_AUTO_LAUNCH_DEVICE)?.let { dev ->
            Toast.makeText(this, "Auto-launched via $dev", Toast.LENGTH_SHORT).show()
        }

        obdClient = ObdElmClient(
            scope = lifecycleScope,
            gpsTracker = gpsTracker,
            tripHistory = tripHistory,
            diagLogger = diagLogger,
            fuelPriceProvider = { fuelPriceRepo.priceInfo.value.zarPerLiter },
            initialCalibration = savedCal
        )

        requestRequiredPermissions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val telemetry by obdClient.state.collectAsState()
                val fuelPrice by fuelPriceRepo.priceInfo.collectAsState()
                val trips by tripHistory.trips.collectAsState()
                val datalogStatus by diagLogger.status.collectAsState()
                val updateState by updateManager.state.collectAsState()

                if (showHistoryState.value) {
                    HistoryScreen(
                        trips = trips,
                        datalogStatus = datalogStatus,
                        preferKmPerL = preferKmPerLState.value,
                        onBack = { showHistoryState.value = false },
                        onSaveActiveTrip = {
                            val saved = tripHistory.finalizeActiveTripIfMeaningful()
                            if (saved != null) {
                                obdClient.resetTripAndPeaks(saveCurrentToHistory = false)
                                Toast.makeText(
                                    this,
                                    "Saved trip (${"%.1f".format(saved.distanceKm)} km · R${"%.2f".format(saved.fuelCostZar)})",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(this, "Active trip too short to save yet", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onUpdateNote = { id, note -> tripHistory.updateTripNote(id, note) },
                        onDeleteTrip = { id -> tripHistory.deleteTrip(id) },
                        onToggleDatalog = { enabled -> diagLogger.setEnabled(enabled) },
                        onStartNewDatalog = {
                            val st = obdClient.state.value
                            diagLogger.startNewSession(
                                deviceName = st.deviceName.ifEmpty { "OBDII" },
                                protocol = st.protocolLabel,
                                vin = st.vin,
                                ecuSw = st.ecuSoftware,
                                calibration = st.calibration
                            )
                            Toast.makeText(this, "Started new CSV datalog", Toast.LENGTH_SHORT).show()
                        },
                        onShareDatalog = { file -> shareDatalogFile(file) },
                        onDeleteDatalog = { file -> diagLogger.deleteFile(file) },
                        onScanEcuBlocks = {
                            if (obdClient.requestEcuBlockScan()) {
                                Toast.makeText(
                                    this,
                                    "Scanning ECU 21xx blocks into active CSV...",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this,
                                    "Connect to car (KWP2000 live) first to scan ECU blocks",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    )
                } else {
                    DashboardScreen(
                        state = telemetry,
                        fuelPrice = fuelPrice,
                        updateState = updateState,
                        tripCount = trips.size,
                        pairedDevices = pairedDevicesState.value,
                        preferKmPerL = preferKmPerLState.value,
                        autoLaunchEnabled = autoLaunchEnabledState.value,
                        autoLaunchTriggers = autoLaunchTriggersState.value,
                        canDrawOverlays = canDrawOverlaysState.value,
                        onOpenHistory = { showHistoryState.value = true },
                        onCheckUpdate = { updateManager.checkForUpdates(silent = false) },
                        onInstallUpdate = {
                            updateManager.downloadAndInstall {
                                pendingInstallAfterPermission = true
                                Toast.makeText(
                                    this,
                                    "Enable 'Allow from this source', then return to install update",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        onToggleEconomyUnit = {
                            val next = !preferKmPerLState.value
                            preferKmPerLState.value = next
                            getPrefs().edit().putBoolean("prefer_km_per_l", next).apply()
                        },
                        onRefreshDevices = { refreshPairedDevices() },
                        onConnectDevice = { dev -> connectToPairedAddress(dev.address) },
                        onDisconnect = { obdClient.disconnect(userInitiated = true) },
                        onResetFuel = { obdClient.resetFuelUsed() },
                        onResetTrip = { obdClient.resetTripAndPeaks(saveCurrentToHistory = true) },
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
                        onToggleAutoLaunch = { enabled ->
                            AutoLaunchPreferences.setEnabled(this, enabled)
                            autoLaunchEnabledState.value = enabled
                        },
                        onToggleTriggerDevice = { id ->
                            autoLaunchTriggersState.value = AutoLaunchPreferences.toggleTrigger(this, id)
                        },
                        onAddCustomTrigger = { id ->
                            autoLaunchTriggersState.value = AutoLaunchPreferences.addTrigger(this, id)
                        },
                        onRemoveTrigger = { id ->
                            autoLaunchTriggersState.value = AutoLaunchPreferences.removeTrigger(this, id)
                        },
                        onRequestOverlayPermission = { openOverlayPermissionSettings() },
                        onUpdateCalibration = { cal ->
                            saveCalibration(cal)
                            obdClient.updateCalibration(cal)
                            Toast.makeText(
                                this,
                                "Saved calibration (RPM ×${"%.4f".format(cal.scale)}, ECT B${cal.coolantByteIndex})",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(BluetoothAutoLaunchReceiver.EXTRA_AUTO_LAUNCH_DEVICE)?.let { dev ->
            Toast.makeText(this, "Auto-launched via $dev", Toast.LENGTH_SHORT).show()
        }
        if (hasBluetoothConnectPermission()) {
            refreshPairedDevices()
            gpsTracker.start()
            obdClient.ensureReconnectingIfTargetSet()
            if (obdClient.state.value.connectionState == ConnectionState.DISCONNECTED) {
                autoConnectObdIfPaired()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        canDrawOverlaysState.value = checkCanDrawOverlays()
        autoLaunchEnabledState.value = AutoLaunchPreferences.isEnabled(this)
        autoLaunchTriggersState.value = AutoLaunchPreferences.getTriggers(this)
        if (pendingInstallAfterPermission) {
            pendingInstallAfterPermission = false
            updateManager.retryInstallIfDownloaded {
                Toast.makeText(this, "Install permission still disabled", Toast.LENGTH_SHORT).show()
            }
        }
        if (hasBluetoothConnectPermission()) {
            refreshPairedDevices()
            gpsTracker.start()
            obdClient.ensureReconnectingIfTargetSet()
            if (obdClient.state.value.connectionState == ConnectionState.DISCONNECTED) {
                autoConnectObdIfPaired()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        fuelPriceRepo.stop()
        obdClient.disconnect(userInitiated = false)
        diagLogger.shutdown()
        gpsTracker.stop()
    }

    private fun shareDatalogFile(file: File) {
        try {
            diagLogger.flushNow()
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Swift 1.2 OBD Datalog — ${file.name}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(sendIntent, "Send OBD Datalog CSV"))
        } catch (e: Exception) {
            Toast.makeText(this, "Share failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun getPrefs() = getSharedPreferences("swift_obd_prefs", Context.MODE_PRIVATE)

    private fun loadSavedCalibration(): RpmCalibration {
        val prefs = getPrefs()
        return RpmCalibration(
            byteIndex = prefs.getInt("rpm_idx", 23),
            widthBytes = prefs.getInt("rpm_width", 2),
            scale = prefs.getFloat("rpm_scale", 0.4375f).toDouble(),
            throttleByteIndex = prefs.getInt("tps_idx", 27),
            throttleIdleBaseline = prefs.getInt("tps_idle", 143),
            coolantByteIndex = prefs.getInt("ect_idx", 21),
            engineTempByteIndex = prefs.getInt("eng_idx", 17),
            tempUseBoschScale = prefs.getBoolean("temp_bosch_scale", true)
        )
    }

    private fun saveCalibration(cal: RpmCalibration) {
        getPrefs().edit()
            .putInt("rpm_idx", cal.byteIndex)
            .putInt("rpm_width", cal.widthBytes)
            .putFloat("rpm_scale", cal.scale.toFloat())
            .putInt("tps_idx", cal.throttleByteIndex)
            .putInt("tps_idle", cal.throttleIdleBaseline)
            .putInt("ect_idx", cal.coolantByteIndex)
            .putInt("eng_idx", cal.engineTempByteIndex)
            .putBoolean("temp_bosch_scale", cal.tempUseBoschScale)
            .apply()
    }

    private fun checkCanDrawOverlays(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun openOverlayPermissionSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(
                this,
                "Allow 'Display over other apps' for hands-free Bluetooth auto-launch",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Open App Settings → Display over other apps", Toast.LENGTH_LONG).show()
        }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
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
        val savedAddr = getPrefs().getString("last_obd_address", null)
        val preferred = pairedDevicesState.value.firstOrNull { it.address == savedAddr }
            ?: pairedDevicesState.value.firstOrNull {
                val u = it.name.uppercase()
                u.contains("OBD") || u.contains("ELM")
            }
        if (preferred != null) {
            connectToPairedAddress(preferred.address)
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
        getPrefs().edit().putString("last_obd_address", address).apply()
        gpsTracker.start()
        obdClient.connectBluetooth(adapter, device)
    }
}
