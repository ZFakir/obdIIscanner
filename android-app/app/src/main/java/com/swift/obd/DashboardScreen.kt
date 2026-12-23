package com.swift.obd

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// 1980s Citroën BX Digit / CX Series 2 Dichroic LCD & VFD Palette
private val BinnacleChassis = Color(0xFF0A0C09)
private val GlassRecess = Color(0xFF050805)
private val BezelTrim = Color(0xFF232C21)
private val LcdHairline = Color(0xFF1E2D1E)
private val LcdGhost = Color(0xFF141D14)
private val LcdGhostAmber = Color(0xFF211A0B)
private val PhosphorGreen = Color(0xFF7EFF55)
private val PhosphorSoft = Color(0xFF56C93E)
private val PhosphorDim = Color(0xFF476942)
private val FrenchAmber = Color(0xFFFFAE00)
private val AmberDim = Color(0xFF7A5612)
private val AlertVermilion = Color(0xFFFF3319)
private val ColdIce = Color(0xFF5CD6FF)

private val ChamferOuter = CutCornerShape(10.dp)
private val ChamferSmall = CutCornerShape(5.dp)

@Composable
fun DashboardScreen(
    state: TelemetryState,
    fuelPrice: FuelPriceInfo,
    updateState: AppUpdateState,
    tripCount: Int,
    pairedDevices: List<PairedBtDevice>,
    preferKmPerL: Boolean,
    autoLaunchEnabled: Boolean,
    autoLaunchTriggers: List<String>,
    canDrawOverlays: Boolean,
    onOpenHistory: () -> Unit,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onToggleEconomyUnit: () -> Unit,
    onRefreshDevices: () -> Unit,
    onConnectDevice: (PairedBtDevice) -> Unit,
    onDisconnect: () -> Unit,
    onResetFuel: () -> Unit,
    onResetTrip: () -> Unit,
    onRefreshFuelPrice: () -> Unit,
    onToggleAutoLaunch: (Boolean) -> Unit,
    onToggleTriggerDevice: (String) -> Unit,
    onAddCustomTrigger: (String) -> Unit,
    onRemoveTrigger: (String) -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onUpdateCalibration: (RpmCalibration) -> Unit
) {
    var showDevicePicker by remember { mutableStateOf(false) }
    var showCalibrationDialog by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showAutoLaunchDialog by remember { mutableStateOf(false) }

    val isLive = state.connectionState in setOf(
        ConnectionState.LIVE_OBD,
        ConnectionState.LIVE_KWP2000
    )
    val isRedline = state.rpm >= SwiftSpecs.REDLINE_RPM
    val outerBg = if (isRedline) Color(0xFF1A0705) else BinnacleChassis

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = outerBg
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Ultra-slim bezel hardware strip (mode LED, Hz/ms telemetry, Update badge, History, BT & settings)
            BezelControlStrip(
                state = state,
                isLive = isLive,
                tripCount = tripCount,
                hasUpdate = updateState.available != null,
                onOpenUpdate = { showUpdateDialog = true },
                onOpenHistory = onOpenHistory,
                onOpenBluetooth = {
                    onRefreshDevices()
                    showDevicePicker = true
                },
                onOpenSettings = { showCalibrationDialog = true }
            )

            // Single unified retro Citroën binnacle fitting 100% on screen (zero scroll)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(ChamferOuter)
                    .background(GlassRecess)
                    .border(
                        width = 1.5.dp,
                        color = if (isRedline) AlertVermilion else BezelTrim,
                        shape = ChamferOuter
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                val isLandscape = maxWidth > maxHeight * 1.15f

                if (isLandscape) {
                    LandscapeBinnacle(
                        state = state,
                        fuelPrice = fuelPrice,
                        preferKmPerL = preferKmPerL,
                        onToggleEconomyUnit = onToggleEconomyUnit,
                        onResetFuel = onResetFuel,
                        onResetTrip = onResetTrip
                    )
                } else {
                    PortraitBinnacle(
                        state = state,
                        fuelPrice = fuelPrice,
                        preferKmPerL = preferKmPerL,
                        onToggleEconomyUnit = onToggleEconomyUnit,
                        onResetFuel = onResetFuel,
                        onResetTrip = onResetTrip
                    )
                }
            }
        }
    }

    if (showDevicePicker) {
        BluetoothPickerDialog(
            pairedDevices = pairedDevices,
            isLive = isLive || state.connectionState == ConnectionState.RECONNECTING || state.connectionState == ConnectionState.CONNECTING,
            autoLaunchEnabled = autoLaunchEnabled,
            autoLaunchCount = autoLaunchTriggers.size,
            onDismiss = { showDevicePicker = false },
            onRefresh = onRefreshDevices,
            onSelect = {
                showDevicePicker = false
                onConnectDevice(it)
            },
            onOpenAutoLaunch = {
                showDevicePicker = false
                onRefreshDevices()
                showAutoLaunchDialog = true
            },
            onDisconnect = {
                showDevicePicker = false
                onDisconnect()
            }
        )
    }

    if (showCalibrationDialog) {
        CalibrationDialog(
            state = state,
            fuelPrice = fuelPrice,
            updateState = updateState,
            preferKmPerL = preferKmPerL,
            autoLaunchEnabled = autoLaunchEnabled,
            autoLaunchTriggers = autoLaunchTriggers,
            canDrawOverlays = canDrawOverlays,
            onToggleEconomyUnit = onToggleEconomyUnit,
            onResetTrip = onResetTrip,
            onRefreshFuelPrice = onRefreshFuelPrice,
            onOpenAutoLaunchDialog = {
                showCalibrationDialog = false
                onRefreshDevices()
                showAutoLaunchDialog = true
            },
            onOpenUpdateDialog = {
                showCalibrationDialog = false
                showUpdateDialog = true
                onCheckUpdate()
            },
            onApplyCalibration = {
                onUpdateCalibration(it)
                showCalibrationDialog = false
            },
            onDismiss = { showCalibrationDialog = false }
        )
    }

    if (showAutoLaunchDialog) {
        AutoLaunchDialog(
            enabled = autoLaunchEnabled,
            triggers = autoLaunchTriggers,
            pairedDevices = pairedDevices,
            canDrawOverlays = canDrawOverlays,
            onToggleEnabled = onToggleAutoLaunch,
            onToggleTrigger = onToggleTriggerDevice,
            onAddCustomTrigger = onAddCustomTrigger,
            onRemoveTrigger = onRemoveTrigger,
            onRefreshDevices = onRefreshDevices,
            onRequestOverlayPermission = onRequestOverlayPermission,
            onDismiss = { showAutoLaunchDialog = false }
        )
    }

    if (showUpdateDialog) {
        AppUpdateDialog(
            updateState = updateState,
            onCheckAgain = onCheckUpdate,
            onDownloadInstall = onInstallUpdate,
            onDismiss = { showUpdateDialog = false }
        )
    }
}

@Composable
private fun BezelControlStrip(
    state: TelemetryState,
    isLive: Boolean,
    tripCount: Int,
    hasUpdate: Boolean,
    onOpenUpdate: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenBluetooth: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val ledColor = when (state.connectionState) {
        ConnectionState.LIVE_OBD, ConnectionState.LIVE_KWP2000 -> PhosphorGreen
        ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> FrenchAmber
        ConnectionState.ERROR -> AlertVermilion
        ConnectionState.DISCONNECTED -> PhosphorDim
    }
    val modeCode = when (state.connectionState) {
        ConnectionState.LIVE_KWP2000 -> "KWP"
        ConnectionState.LIVE_OBD -> "OBD"
        ConnectionState.CONNECTING -> "SYNC"
        ConnectionState.RECONNECTING -> "WAIT"
        ConnectionState.ERROR -> "ERR"
        ConnectionState.DISCONNECTED -> "OFF"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(ChamferSmall)
            .background(Color(0xFF101410))
            .border(1.dp, LcdHairline, ChamferSmall)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(width = 10.dp, height = 6.dp)
                    .background(ledColor)
            )
            Text(
                text = modeCode,
                color = ledColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 1.sp
            )
            if (isLive) {
                Text(
                    text = "${"%.1f".format(state.sampleHz)}Hz · ${state.latencyMs}ms",
                    color = PhosphorDim,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
            } else {
                Text(
                    text = state.statusMessage,
                    color = PhosphorDim,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (hasUpdate) {
                Box(
                    modifier = Modifier
                        .clip(ChamferSmall)
                        .background(Color(0xFF211704))
                        .border(1.dp, FrenchAmber, ChamferSmall)
                        .clickable { onOpenUpdate() }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "UPD",
                        color = FrenchAmber,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Row(
                modifier = Modifier
                    .clip(ChamferSmall)
                    .background(Color(0xFF0A100A))
                    .border(1.dp, LcdHairline, ChamferSmall)
                    .clickable { onOpenHistory() }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    Icons.Default.History,
                    contentDescription = "History",
                    tint = FrenchAmber,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (tripCount > 0) "LOG $tripCount" else "LOG",
                    color = FrenchAmber,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            IconButton(onClick = onOpenBluetooth, modifier = Modifier.size(30.dp)) {
                Icon(
                    imageVector = if (isLive) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                    contentDescription = "Bluetooth",
                    tint = if (isLive) PhosphorGreen else FrenchAmber,
                    modifier = Modifier.size(17.dp)
                )
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(30.dp)) {
                Icon(
                    Icons.Default.Tune,
                    contentDescription = "Settings",
                    tint = PhosphorSoft,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun PortraitBinnacle(
    state: TelemetryState,
    fuelPrice: FuelPriceInfo,
    preferKmPerL: Boolean,
    onToggleEconomyUnit: () -> Unit,
    onResetFuel: () -> Unit,
    onResetTrip: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Unified Tachometer + Concentric Throttle Arc + Center 7-Segment Core + Flanking Wings
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            UnifiedTachometerFace(
                state = state,
                onResetTrip = onResetTrip,
                modifier = Modifier.fillMaxSize()
            )

            // Left lower cheek: Thermal segmented bars (Coolant + Engine)
            ThermalWing(
                state = state,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 2.dp, bottom = 4.dp)
            )

            // Right lower cheek: Fuel economy + Fuel flow + TPS %
            FuelWing(
                state = state,
                preferKmPerL = preferKmPerL,
                onToggleEconomyUnit = onToggleEconomyUnit,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 2.dp, bottom = 4.dp)
            )
        }

        // Recessed hairline divider
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(LcdHairline)
        )

        // Bottom Citroën annunciator / telltale & trip odometer bar
        AnnunciatorFooterStrip(
            state = state,
            fuelPrice = fuelPrice,
            preferKmPerL = preferKmPerL,
            showTripAvg = false,
            onToggleEconomyUnit = onToggleEconomyUnit,
            onResetFuel = onResetFuel,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 2.dp)
        )
    }
}

@Composable
private fun LandscapeBinnacle(
    state: TelemetryState,
    fuelPrice: FuelPriceInfo,
    preferKmPerL: Boolean,
    onToggleEconomyUnit: () -> Unit,
    onResetFuel: () -> Unit,
    onResetTrip: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left wing: Thermal segmented bars
            ThermalWing(
                state = state,
                modifier = Modifier
                    .width(96.dp)
                    .fillMaxHeight()
                    .padding(vertical = 6.dp)
            )

            // Center hero: Unified Segmented Tachometer + Concentric Throttle + 7-Seg Digital Core
            UnifiedTachometerFace(
                state = state,
                onResetTrip = onResetTrip,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            // Right wing: Fuel economy + Fuel flow + Throttle %
            FuelWing(
                state = state,
                preferKmPerL = preferKmPerL,
                onToggleEconomyUnit = onToggleEconomyUnit,
                modifier = Modifier
                    .width(106.dp)
                    .fillMaxHeight()
                    .padding(vertical = 6.dp)
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(LcdHairline)
        )

        AnnunciatorFooterStrip(
            state = state,
            fuelPrice = fuelPrice,
            preferKmPerL = preferKmPerL,
            showTripAvg = true,
            onToggleEconomyUnit = onToggleEconomyUnit,
            onResetFuel = onResetFuel,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 5.dp, bottom = 1.dp)
        )
    }
}

/**
 * The centerpiece single-instrument tachometer:
 * - Outer 40-segment stepped Citroën VFD RPM arc (0–8000, growing segment height, peak-hold marker, idle notch)
 * - Inner 20-segment concentric French Amber Throttle (TPS) arc
 * - Center 0ms-lag custom 7-segment LCD digital RPM + Speed + Peak readout
 */
@Composable
private fun UnifiedTachometerFace(
    state: TelemetryState,
    onResetTrip: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 1-frame (16ms) segment tracking for zero perceptible UI latency
    val smoothRpm by animateFloatAsState(
        targetValue = state.rpm.toFloat().coerceIn(0f, SwiftSpecs.MAX_RPM.toFloat()),
        animationSpec = tween(durationMillis = 16, easing = LinearEasing),
        label = "vfdRpm"
    )
    val smoothTps by animateFloatAsState(
        targetValue = (state.throttlePct ?: 0.0).toFloat().coerceIn(0f, 100f),
        animationSpec = tween(durationMillis = 16, easing = LinearEasing),
        label = "vfdTps"
    )

    val rpmColor = when {
        state.rpm >= SwiftSpecs.REDLINE_RPM -> AlertVermilion
        state.rpm >= SwiftSpecs.SHIFT_WARN_RPM -> FrenchAmber
        else -> PhosphorGreen
    }

    val scalePaint = remember {
        Paint().apply {
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
    }

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        val dial = if (maxWidth < maxHeight) maxWidth else maxHeight
        val rpmDigitH = (dial * 0.135f).coerceIn(26.dp, 46.dp)
        val rpmDigitW = rpmDigitH * 0.56f
        val rpmThick = (rpmDigitH * 0.105f).coerceIn(2.6.dp, 4.6.dp)
        val spdDigitH = (dial * 0.075f).coerceIn(16.dp, 26.dp)
        val spdDigitW = spdDigitH * 0.56f
        val spdThick = (spdDigitH * 0.11f).coerceIn(1.8.dp, 2.8.dp)

        Canvas(modifier = Modifier.fillMaxSize()) {
            val minDim = min(size.width, size.height)
            val cx = size.width / 2f
            val cy = size.height * 0.51f
            val outerR = minDim * 0.46f

            val startDeg = 148f
            val sweepTotal = 244f
            val totalSegs = 40 // 200 RPM per block (0..8000)
            val segStepDeg = sweepTotal / totalSegs
            val gapDeg = 1.6f

            val litCount = ((smoothRpm / SwiftSpecs.MAX_RPM.toFloat()) * totalSegs).roundToInt()
                .coerceIn(0, totalSegs)
            val peakSeg = if (state.peakRpm > 0) {
                ((state.peakRpm.toFloat() / SwiftSpecs.MAX_RPM.toFloat()) * totalSegs).roundToInt()
                    .coerceIn(1, totalSegs) - 1
            } else -1

            // Subtle smoked-glass concentric reticle rings
            drawCircle(
                color = LcdHairline.copy(alpha = 0.55f),
                radius = outerR + 3.dp.toPx(),
                center = Offset(cx, cy),
                style = Stroke(width = 1.dp.toPx())
            )

            // 1. OUTER 40-SEGMENT STEPPED CITROËN VFD TACHOMETER RING
            for (i in 0 until totalSegs) {
                val segRpm = (i + 1) * (SwiftSpecs.MAX_RPM / totalSegs)
                val progress = i.toFloat() / (totalSegs - 1).toFloat()

                // BX Digit iconic stepped growth: segments grow taller as RPM climbs
                val baseThick = minDim * 0.055f
                val extraThick = minDim * 0.048f * progress
                val rOut = outerR
                val rIn = outerR - (baseThick + extraThick)

                val a0 = startDeg + i * segStepDeg + gapDeg * 0.5f
                val a1 = startDeg + (i + 1) * segStepDeg - gapDeg * 0.5f

                val isLit = i < litCount
                val isPeakHold = (i == peakSeg && peakSeg >= litCount)

                val segColor = when {
                    isPeakHold -> if (segRpm >= SwiftSpecs.REDLINE_RPM) AlertVermilion else FrenchAmber
                    !isLit -> when {
                        segRpm >= SwiftSpecs.REDLINE_RPM -> Color(0xFF281210)
                        segRpm >= SwiftSpecs.SHIFT_WARN_RPM -> Color(0xFF241C0C)
                        else -> LcdGhost
                    }
                    segRpm >= SwiftSpecs.REDLINE_RPM -> AlertVermilion
                    segRpm >= SwiftSpecs.SHIFT_WARN_RPM -> FrenchAmber
                    else -> PhosphorGreen
                }

                drawRadialTrapezoid(
                    cx = cx,
                    cy = cy,
                    rInner = rIn,
                    rOuter = rOut,
                    startDeg = a0,
                    endDeg = a1,
                    color = segColor
                )

                // Phosphor bloom halo on the active leading edge & redline segments
                if (isLit && (i >= litCount - 2 || segRpm >= SwiftSpecs.REDLINE_RPM)) {
                    drawRadialTrapezoid(
                        cx = cx,
                        cy = cy,
                        rInner = rIn - 1.5.dp.toPx(),
                        rOuter = rOut + 1.5.dp.toPx(),
                        startDeg = a0,
                        endDeg = a1,
                        color = segColor.copy(alpha = 0.22f)
                    )
                }
            }

            // Swift 1.2 Idle Band bracket (650 - 800 RPM) on outer rim
            val idleStart = startDeg + (SwiftSpecs.IDLE_MIN_RPM.toFloat() / SwiftSpecs.MAX_RPM) * sweepTotal
            val idleSweep = ((SwiftSpecs.IDLE_MAX_RPM - SwiftSpecs.IDLE_MIN_RPM).toFloat() / SwiftSpecs.MAX_RPM) * sweepTotal
            val idleR = outerR + 5.dp.toPx()
            drawArc(
                color = PhosphorSoft,
                startAngle = idleStart,
                sweepAngle = idleSweep,
                useCenter = false,
                topLeft = Offset(cx - idleR, cy - idleR),
                size = Size(idleR * 2f, idleR * 2f),
                style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Butt)
            )

            // 6200 RPM Rev-Limiter notch outside redline
            val cutDeg = startDeg + (SwiftSpecs.REV_LIMIT_RPM.toFloat() / SwiftSpecs.MAX_RPM) * sweepTotal
            val cutRad = cutDeg * PI / 180.0
            drawLine(
                color = AlertVermilion,
                start = Offset(cx + ((outerR + 1.dp.toPx()) * cos(cutRad)).toFloat(), cy + ((outerR + 1.dp.toPx()) * sin(cutRad)).toFloat()),
                end = Offset(cx + ((outerR + 8.dp.toPx()) * cos(cutRad)).toFloat(), cy + ((outerR + 8.dp.toPx()) * sin(cutRad)).toFloat()),
                strokeWidth = 2.5.dp.toPx(),
                cap = StrokeCap.Butt
            )

            // 2. INNER CONCENTRIC 20-SEGMENT THROTTLE (TPS) ARC
            val tpsSegs = 20
            val tpsStep = sweepTotal / tpsSegs
            val tpsGap = 2.2f
            val tpsLit = ((smoothTps / 100f) * tpsSegs).roundToInt().coerceIn(0, tpsSegs)
            val tpsOuterR = outerR - minDim * 0.118f
            val tpsInnerR = tpsOuterR - minDim * 0.022f

            for (i in 0 until tpsSegs) {
                val a0 = startDeg + i * tpsStep + tpsGap * 0.5f
                val a1 = startDeg + (i + 1) * tpsStep - tpsGap * 0.5f
                val isLit = i < tpsLit
                val col = when {
                    !isLit -> LcdGhostAmber
                    i >= 16 -> AlertVermilion
                    else -> FrenchAmber
                }
                drawRadialTrapezoid(
                    cx = cx,
                    cy = cy,
                    rInner = tpsInnerR,
                    rOuter = tpsOuterR,
                    startDeg = a0,
                    endDeg = a1,
                    color = col
                )
            }

            // 3. SCALE NUMERALS (0..8 x1000) INSIDE THE CONCENTRIC ARC
            val numR = tpsInnerR - minDim * 0.048f
            scalePaint.textSize = (minDim * 0.042f).coerceIn(18f, 44f)
            drawIntoCanvas { canvas ->
                for (k in 0..8) {
                    val deg = startDeg + (k / 8f) * sweepTotal
                    val rad = deg * PI / 180.0
                    val nx = cx + (numR * cos(rad)).toFloat()
                    val ny = cy + (numR * sin(rad)).toFloat() + scalePaint.textSize * 0.35f
                    val isActiveNum = (smoothRpm / 1000f) >= (k - 0.15f)
                    scalePaint.color = when {
                        k >= 6 -> if (isActiveNum) AlertVermilion.toArgb() else Color(0xFF7A281E).toArgb()
                        k == 5 -> if (isActiveNum) FrenchAmber.toArgb() else AmberDim.toArgb()
                        else -> if (isActiveNum) PhosphorGreen.toArgb() else PhosphorDim.toArgb()
                    }
                    canvas.nativeCanvas.drawText(k.toString(), nx, ny, scalePaint)
                }
            }
        }

        // 4. CENTER DIGITAL 7-SEGMENT LCD CORE (0ms instant update)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(top = (dial * 0.035f).coerceIn(4.dp, 14.dp))
        ) {
            // Shift / Redline chevron annunciator bar
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val shiftLit = state.rpm >= SwiftSpecs.SHIFT_WARN_RPM
                val redLit = state.rpm >= SwiftSpecs.REDLINE_RPM
                for (idx in 0 until 5) {
                    val barCol = when {
                        redLit -> AlertVermilion
                        shiftLit && idx in 1..3 -> FrenchAmber
                        else -> LcdGhost
                    }
                    Box(
                        modifier = Modifier
                            .width(12.dp)
                            .height(3.dp)
                            .background(barCol)
                    )
                }
            }

            // Hero 4-digit 7-segment RPM readout (no animation delay!)
            SevenSegmentNumber(
                text = state.rpm.coerceIn(0, 9999).toString().padStart(4, ' '),
                litColor = rpmColor,
                ghostColor = LcdGhost,
                digitHeight = rpmDigitH,
                digitWidth = rpmDigitW,
                segmentThickness = rpmThick,
                spacing = (dial * 0.014f).coerceIn(3.dp, 5.dp)
            )

            // Crisp hairline separator inside central LCD window
            Box(
                modifier = Modifier
                    .width((dial * 0.28f).coerceIn(68.dp, 108.dp))
                    .height(1.dp)
                    .background(LcdHairline)
            )

            // Nested Speed + Peak RPM inside the same dial center
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    SevenSegmentNumber(
                        text = state.speedKmh.roundToInt().coerceIn(0, 299).toString().padStart(3, ' '),
                        litColor = FrenchAmber,
                        ghostColor = LcdGhostAmber,
                        digitHeight = spdDigitH,
                        digitWidth = spdDigitW,
                        segmentThickness = spdThick,
                        spacing = (dial * 0.008f).coerceIn(2.dp, 3.dp)
                    )
                    Column(horizontalAlignment = Alignment.Start) {
                        Box(
                            modifier = Modifier
                                .size(4.dp)
                                .background(
                                    if (state.speedSourceLabel.contains("GPS") || state.speedSourceLabel == "OBD" || state.speedSourceLabel == "SIM")
                                        PhosphorGreen else AmberDim
                                )
                        )
                        Text(
                            text = "km/h",
                            color = AmberDim,
                            fontSize = 8.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // Peak RPM marker (tap to reset peaks & trip)
                Column(
                    horizontalAlignment = Alignment.End,
                    modifier = Modifier.clickable { onResetTrip() }
                ) {
                    Text(
                        text = "▲${if (state.peakRpm > 0) state.peakRpm else "----"}",
                        color = if (state.peakRpm >= SwiftSpecs.REDLINE_RPM) AlertVermilion else PhosphorDim,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "×1",
                        color = LcdHairline,
                        fontSize = 8.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

/**
 * Left cheek of the binnacle:
 * Vertical segmented Citroën thermal bargraph + ISO Coolant & Engine Temp symbols + numbers only.
 */
@Composable
private fun ThermalWing(
    state: TelemetryState,
    modifier: Modifier = Modifier
) {
    val coolant = state.coolantTempC
    val engine = state.engineTempC

    val coolantColor = when {
        coolant == null -> PhosphorDim
        coolant >= 102 -> AlertVermilion
        coolant < 65 -> ColdIce
        else -> PhosphorGreen
    }
    val engineColor = when {
        engine == null -> PhosphorDim
        engine >= 108 -> AlertVermilion
        engine < 65 -> ColdIce
        else -> FrenchAmber
    }
    val coolantFill = coolant?.let { ((it - 40f) / 80f).coerceIn(0f, 1f) } ?: 0f

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Bottom,
        horizontalAlignment = Alignment.Start
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Classic Citroën vertical 8-segment thermal bar
            VerticalLcdBar(
                fill = coolantFill,
                segments = 8,
                lowColor = ColdIce,
                midColor = PhosphorGreen,
                highColor = AlertVermilion,
                modifier = Modifier
                    .width(12.dp)
                    .height(62.dp)
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Coolant temp: ISO thermometer-in-waves icon + numeric °
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    CoolantIsoIcon(color = coolantColor, modifier = Modifier.size(16.dp))
                    Text(
                        text = coolant?.let { "${it}°" } ?: "--°",
                        color = coolantColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Engine / Oil temp: ISO oil/engine droplet icon + numeric °
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OilTempIsoIcon(color = engineColor, modifier = Modifier.size(16.dp))
                    Text(
                        text = engine?.let { "${it}°" } ?: "--°",
                        color = engineColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

/**
 * Right cheek of the binnacle:
 * Fuel Economy (tap to toggle L/100 <-> km/L), Fuel Flow (L/h) with vertical segmented burn bar, and TPS %.
 */
@Composable
private fun FuelWing(
    state: TelemetryState,
    preferKmPerL: Boolean,
    onToggleEconomyUnit: () -> Unit,
    modifier: Modifier = Modifier
) {
    val econVal = if (preferKmPerL) {
        state.fuelEconomyKmPerL?.let { "%.1f".format(it) } ?: "--.-"
    } else {
        state.fuelEconomyL100km?.let { "%.1f".format(it) } ?: "--.-"
    }
    val econUnit = if (preferKmPerL) "km/L" else "L/100"
    val fuelMlPerSec = state.fuelConsumptionMlPerSec
    val fuelFill = fuelMlPerSec?.let { (it / 3.9).toFloat().coerceIn(0f, 1f) } ?: 0f
    val tpsVal = state.throttlePct?.roundToInt()

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Bottom,
        horizontalAlignment = Alignment.End
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // Fuel economy (tappable to switch L/100km <-> km/L)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.clickable { onToggleEconomyUnit() }
                ) {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = econVal,
                            color = PhosphorGreen,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = econUnit,
                            color = PhosphorDim,
                            fontSize = 8.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    FuelPumpIsoIcon(color = PhosphorGreen, modifier = Modifier.size(16.dp))
                }

                // Instantaneous burn rate in mL/s
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = fuelMlPerSec?.let { "%.2f".format(it) } ?: "-.--",
                        color = FrenchAmber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "mL/s",
                        color = AmberDim,
                        fontSize = 8.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Throttle butterfly %
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = tpsVal?.let { "$it%" } ?: "--%",
                        color = if ((tpsVal ?: 0) >= 80) AlertVermilion else FrenchAmber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    ThrottleIsoIcon(
                        color = if ((tpsVal ?: 0) >= 80) AlertVermilion else FrenchAmber,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }

            // Vertical 8-segment fuel burn bargraph
            VerticalLcdBar(
                fill = fuelFill,
                segments = 8,
                lowColor = PhosphorGreen,
                midColor = FrenchAmber,
                highColor = AlertVermilion,
                modifier = Modifier
                    .width(12.dp)
                    .height(62.dp)
            )
        }
    }
}

/**
 * Bottom integrated Citroën telltale & trip odometer bar (symbols + compact numbers only).
 */
@Composable
private fun AnnunciatorFooterStrip(
    state: TelemetryState,
    fuelPrice: FuelPriceInfo,
    preferKmPerL: Boolean,
    showTripAvg: Boolean,
    onToggleEconomyUnit: () -> Unit,
    onResetFuel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val voltColor = when {
        state.voltage == null -> PhosphorDim
        state.voltage >= 13.0 -> PhosphorGreen
        state.voltage >= 12.0 -> FrenchAmber
        else -> AlertVermilion
    }
    val dtcColor = when (state.dtcCount) {
        null -> LcdGhost
        0 -> PhosphorDim
        else -> AlertVermilion
    }
    val avgStr = if (preferKmPerL) {
        state.tripAvgKmPerL?.let { "⌀%.1f".format(it) } ?: "⌀--"
    } else {
        state.tripAvgL100km?.let { "⌀%.1f".format(it) } ?: "⌀--"
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Battery symbol + Voltage
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            BatteryIsoIcon(color = voltColor, modifier = Modifier.size(width = 18.dp, height = 13.dp))
            Text(
                text = state.voltage?.let { "%.1fV".format(it) } ?: "--.-V",
                color = voltColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        // MIL / Check Engine symbol + DTC count
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CheckEngineIsoIcon(color = dtcColor, modifier = Modifier.size(width = 18.dp, height = 13.dp))
            Text(
                text = state.dtcCount?.toString() ?: "-",
                color = dtcColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        // Compact LCD Trip Computer: distance · cumulative fuel (mL) · live ZAR cost + 1-tap reset
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            val fuelMl = state.tripFuelMl
            val tripFuelStr = if (fuelMl < 100.0) {
                "Σ%.1fmL".format(fuelMl)
            } else {
                "Σ${fuelMl.roundToInt()}mL"
            }
            val costZar = state.tripFuelLiters * fuelPrice.zarPerLiter
            val costStr = "R%.2f".format(costZar)

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .clip(ChamferSmall)
                    .background(Color(0xFF0C120C))
                    .border(1.dp, LcdHairline, ChamferSmall)
                    .clickable { onToggleEconomyUnit() }
                    .padding(horizontal = 6.dp, vertical = 3.dp)
            ) {
                Text(
                    text = "%.1fkm".format(state.tripDistanceKm),
                    color = PhosphorSoft,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = tripFuelStr,
                    color = FrenchAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = costStr,
                    color = PhosphorGreen,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace
                )
                if (showTripAvg) {
                    Text(
                        text = avgStr,
                        color = PhosphorDim,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            // Dedicated 1-tap cumulative fuel (mL) & cost (R) reset button
            Box(
                modifier = Modifier
                    .clip(ChamferSmall)
                    .background(Color(0xFF141108))
                    .border(1.dp, AmberDim, ChamferSmall)
                    .clickable { onResetFuel() }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "↺",
                    color = FrenchAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

/**
 * Vertical segmented Citroën LCD bargraph (8 crisp horizontal blocks with unlit ghosts).
 */
@Composable
private fun VerticalLcdBar(
    fill: Float,
    segments: Int,
    lowColor: Color,
    midColor: Color,
    highColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val gap = 2.dp.toPx()
        val segH = (size.height - gap * (segments - 1)) / segments
        val lit = (fill.coerceIn(0f, 1f) * segments).roundToInt()

        for (i in 0 until segments) {
            // Draw from bottom (i = 0) to top (i = segments - 1)
            val topY = size.height - (i + 1) * segH - i * gap
            val isLit = i < lit
            val frac = i.toFloat() / (segments - 1).toFloat()
            val col = when {
                !isLit -> LcdGhost
                frac >= 0.78f -> highColor
                frac >= 0.25f -> midColor
                else -> lowColor
            }
            drawRect(
                color = col,
                topLeft = Offset(0f, topY),
                size = Size(size.width, segH)
            )
        }
    }
}

/**
 * Authentic beveled 7-segment LCD digital display with unlit '8' ghost segments.
 */
@Composable
private fun SevenSegmentNumber(
    text: String,
    litColor: Color,
    ghostColor: Color,
    digitHeight: Dp,
    digitWidth: Dp,
    segmentThickness: Dp,
    spacing: Dp
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(spacing),
        verticalAlignment = Alignment.CenterVertically
    ) {
        text.forEach { ch ->
            Canvas(
                modifier = Modifier
                    .width(digitWidth)
                    .height(digitHeight)
            ) {
                val mask = sevenSegmentMask(ch)
                drawSevenSegmentDigit(
                    mask = mask,
                    litColor = litColor,
                    ghostColor = ghostColor,
                    thick = segmentThickness.toPx()
                )
            }
        }
    }
}

private fun sevenSegmentMask(ch: Char): Int = when (ch) {
    // Bit order: 0=A(top), 1=B(topRight), 2=C(botRight), 3=D(bot), 4=E(botLeft), 5=F(topLeft), 6=G(mid)
    '0' -> 0b0111111
    '1' -> 0b0000110
    '2' -> 0b1011011
    '3' -> 0b1001111
    '4' -> 0b1100110
    '5' -> 0b1101101
    '6' -> 0b1111101
    '7' -> 0b0000111
    '8' -> 0b1111111
    '9' -> 0b1101111
    '-' -> 0b1000000
    else -> 0
}

private fun DrawScope.drawSevenSegmentDigit(
    mask: Int,
    litColor: Color,
    ghostColor: Color,
    thick: Float
) {
    val w = size.width
    val h = size.height
    val midY = h / 2f
    val pad = thick * 0.55f
    val halfT = thick / 2f
    val gap = thick * 0.18f

    fun hSeg(y: Float, col: Color) {
        val x0 = pad + gap
        val x1 = w - pad - gap
        val path = Path().apply {
            moveTo(x0, y)
            lineTo(x0 + halfT, y - halfT)
            lineTo(x1 - halfT, y - halfT)
            lineTo(x1, y)
            lineTo(x1 - halfT, y + halfT)
            lineTo(x0 + halfT, y + halfT)
            close()
        }
        drawPath(path, color = col, style = Fill)
    }

    fun vSeg(x: Float, y0: Float, y1: Float, col: Color) {
        val top = y0 + gap
        val bot = y1 - gap
        val path = Path().apply {
            moveTo(x, top)
            lineTo(x + halfT, top + halfT)
            lineTo(x + halfT, bot - halfT)
            lineTo(x, bot)
            lineTo(x - halfT, bot - halfT)
            lineTo(x - halfT, top + halfT)
            close()
        }
        drawPath(path, color = col, style = Fill)
    }

    fun c(bit: Int) = if ((mask and (1 shl bit)) != 0) litColor else ghostColor

    hSeg(halfT, c(0))                         // A (top)
    vSeg(w - halfT, halfT, midY, c(1))        // B (top-right)
    vSeg(w - halfT, midY, h - halfT, c(2))    // C (bot-right)
    hSeg(h - halfT, c(3))                     // D (bottom)
    vSeg(halfT, midY, h - halfT, c(4))        // E (bot-left)
    vSeg(halfT, halfT, midY, c(5))            // F (top-left)
    hSeg(midY, c(6))                          // G (middle)
}

private fun DrawScope.drawRadialTrapezoid(
    cx: Float,
    cy: Float,
    rInner: Float,
    rOuter: Float,
    startDeg: Float,
    endDeg: Float,
    color: Color
) {
    val a0 = startDeg * PI / 180.0
    val a1 = endDeg * PI / 180.0
    val path = Path().apply {
        moveTo(cx + (rInner * cos(a0)).toFloat(), cy + (rInner * sin(a0)).toFloat())
        lineTo(cx + (rOuter * cos(a0)).toFloat(), cy + (rOuter * sin(a0)).toFloat())
        lineTo(cx + (rOuter * cos(a1)).toFloat(), cy + (rOuter * sin(a1)).toFloat())
        lineTo(cx + (rInner * cos(a1)).toFloat(), cy + (rInner * sin(a1)).toFloat())
        close()
    }
    drawPath(path, color = color, style = Fill)
}

// --- Custom ISO Automotive Pictograms (No text labels needed!) ---

@Composable
private fun CoolantIsoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.12f
        val cx = size.width * 0.5f
        // Thermometer stem + bulb
        drawLine(color, Offset(cx, size.height * 0.12f), Offset(cx, size.height * 0.65f), sw, StrokeCap.Round)
        drawCircle(color, size.minDimension * 0.14f, Offset(cx, size.height * 0.68f))
        // Side graduations
        drawLine(color, Offset(cx, size.height * 0.25f), Offset(cx + size.width * 0.2f, size.height * 0.25f), sw * 0.85f)
        drawLine(color, Offset(cx, size.height * 0.42f), Offset(cx + size.width * 0.2f, size.height * 0.42f), sw * 0.85f)
        // Water wave underneath
        val wave = Path().apply {
            moveTo(size.width * 0.1f, size.height * 0.88f)
            lineTo(size.width * 0.3f, size.height * 0.80f)
            lineTo(size.width * 0.5f, size.height * 0.88f)
            lineTo(size.width * 0.7f, size.height * 0.80f)
            lineTo(size.width * 0.9f, size.height * 0.88f)
        }
        drawPath(wave, color, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun OilTempIsoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.11f
        // Classic ISO oil can silhouette
        val can = Path().apply {
            moveTo(size.width * 0.12f, size.height * 0.55f)
            lineTo(size.width * 0.26f, size.height * 0.42f)
            lineTo(size.width * 0.62f, size.height * 0.42f)
            lineTo(size.width * 0.84f, size.height * 0.32f)
            lineTo(size.width * 0.68f, size.height * 0.68f)
            lineTo(size.width * 0.22f, size.height * 0.68f)
            close()
        }
        drawPath(can, color, style = Stroke(sw, join = StrokeJoin.Miter))
        // Oil droplet at spout
        drawCircle(color, size.minDimension * 0.09f, Offset(size.width * 0.88f, size.height * 0.56f))
    }
}

@Composable
private fun FuelPumpIsoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.11f
        // Pump body
        drawRect(
            color = color,
            topLeft = Offset(size.width * 0.18f, size.height * 0.14f),
            size = Size(size.width * 0.46f, size.height * 0.74f),
            style = Stroke(sw)
        )
        // Pump display window
        drawRect(
            color = color,
            topLeft = Offset(size.width * 0.27f, size.height * 0.25f),
            size = Size(size.width * 0.28f, size.height * 0.20f)
        )
        // Base
        drawLine(color, Offset(size.width * 0.12f, size.height * 0.88f), Offset(size.width * 0.70f, size.height * 0.88f), sw)
        // Nozzle hose
        val hose = Path().apply {
            moveTo(size.width * 0.64f, size.height * 0.34f)
            lineTo(size.width * 0.82f, size.height * 0.44f)
            lineTo(size.width * 0.82f, size.height * 0.74f)
            lineTo(size.width * 0.72f, size.height * 0.74f)
        }
        drawPath(hose, color, style = Stroke(sw, cap = StrokeCap.Square, join = StrokeJoin.Miter))
    }
}

@Composable
private fun ThrottleIsoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.12f
        val r = size.minDimension * 0.40f
        val c = Offset(size.width / 2f, size.height / 2f)
        // Throttle bore ring + butterfly plate diagonal
        drawCircle(color, r, c, style = Stroke(sw))
        drawLine(
            color = color,
            start = Offset(c.x - r * 0.72f, c.y + r * 0.72f),
            end = Offset(c.x + r * 0.72f, c.y - r * 0.72f),
            strokeWidth = sw * 1.15f,
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun BatteryIsoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.12f
        // Battery case
        drawRect(
            color = color,
            topLeft = Offset(size.width * 0.08f, size.height * 0.24f),
            size = Size(size.width * 0.84f, size.height * 0.68f),
            style = Stroke(sw)
        )
        // Terminals
        drawLine(color, Offset(size.width * 0.25f, size.height * 0.10f), Offset(size.width * 0.25f, size.height * 0.24f), sw * 1.4f)
        drawLine(color, Offset(size.width * 0.75f, size.height * 0.10f), Offset(size.width * 0.75f, size.height * 0.24f), sw * 1.4f)
        // Minus & Plus inside
        val midY = size.height * 0.58f
        drawLine(color, Offset(size.width * 0.20f, midY), Offset(size.width * 0.36f, midY), sw)
        drawLine(color, Offset(size.width * 0.64f, midY), Offset(size.width * 0.80f, midY), sw)
        drawLine(color, Offset(size.width * 0.72f, midY - size.height * 0.14f), Offset(size.width * 0.72f, midY + size.height * 0.14f), sw)
    }
}

@Composable
private fun CheckEngineIsoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.12f
        val engine = Path().apply {
            moveTo(size.width * 0.22f, size.height * 0.32f)
            lineTo(size.width * 0.68f, size.height * 0.32f)
            lineTo(size.width * 0.76f, size.height * 0.46f)
            lineTo(size.width * 0.88f, size.height * 0.46f)
            lineTo(size.width * 0.88f, size.height * 0.76f)
            lineTo(size.width * 0.74f, size.height * 0.76f)
            lineTo(size.width * 0.64f, size.height * 0.86f)
            lineTo(size.width * 0.28f, size.height * 0.86f)
            lineTo(size.width * 0.22f, size.height * 0.72f)
            lineTo(size.width * 0.12f, size.height * 0.72f)
            lineTo(size.width * 0.12f, size.height * 0.44f)
            lineTo(size.width * 0.22f, size.height * 0.44f)
            close()
        }
        drawPath(engine, color, style = Stroke(sw, join = StrokeJoin.Miter))
        drawLine(color, Offset(size.width * 0.35f, size.height * 0.18f), Offset(size.width * 0.58f, size.height * 0.18f), sw)
        drawLine(color, Offset(size.width * 0.46f, size.height * 0.18f), Offset(size.width * 0.46f, size.height * 0.32f), sw)
    }
}

// --- Settings & Bluetooth Dialogs (Matching Citroën Binnacle Theme) ---

@Composable
private fun BluetoothPickerDialog(
    pairedDevices: List<PairedBtDevice>,
    isLive: Boolean,
    autoLaunchEnabled: Boolean,
    autoLaunchCount: Int,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (PairedBtDevice) -> Unit,
    onOpenAutoLaunch: () -> Unit,
    onDisconnect: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BinnacleChassis,
        titleContentColor = PhosphorGreen,
        textContentColor = PhosphorSoft,
        shape = ChamferOuter,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "OBD-II BLUETOOTH",
                    fontWeight = FontWeight.Black,
                    fontSize = 15.sp,
                    fontFamily = FontFamily.Monospace
                )
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = FrenchAmber)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pairedDevices.isEmpty()) {
                    Text(
                        "No paired Bluetooth devices. Pair 'OBDII' (PIN 1234/0000) in Android Bluetooth Settings, then Refresh.",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.height(210.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(pairedDevices) { dev ->
                            val isObd = dev.name.uppercase().contains("OBD") || dev.name.uppercase().contains("ELM")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(ChamferSmall)
                                    .background(if (isObd) Color(0xFF122110) else GlassRecess)
                                    .border(
                                        1.dp,
                                        if (isObd) PhosphorGreen else LcdHairline,
                                        ChamferSmall
                                    )
                                    .clickable { onSelect(dev) }
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        dev.name,
                                        color = if (isObd) PhosphorGreen else PhosphorSoft,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Text(
                                        dev.address,
                                        color = PhosphorDim,
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                if (isObd) {
                                    Text(
                                        "OBD",
                                        color = FrenchAmber,
                                        fontWeight = FontWeight.Black,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = onOpenAutoLaunch,
                    modifier = Modifier.fillMaxWidth(),
                    shape = ChamferSmall
                ) {
                    Text(
                        text = if (autoLaunchEnabled) "AUTO-LAUNCH TRIGGERS ($autoLaunchCount ON)" else "AUTO-LAUNCH TRIGGERS (OFF)",
                        color = if (autoLaunchEnabled) PhosphorGreen else FrenchAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (isLive) {
                    OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth(), shape = ChamferSmall) {
                        Text("STOP / DISCONNECT", color = AlertVermilion, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("CLOSE", color = PhosphorDim, fontFamily = FontFamily.Monospace)
            }
        }
    )
}

@Composable
private fun CalibrationDialog(
    state: TelemetryState,
    fuelPrice: FuelPriceInfo,
    updateState: AppUpdateState,
    preferKmPerL: Boolean,
    autoLaunchEnabled: Boolean,
    autoLaunchTriggers: List<String>,
    canDrawOverlays: Boolean,
    onToggleEconomyUnit: () -> Unit,
    onResetTrip: () -> Unit,
    onRefreshFuelPrice: () -> Unit,
    onOpenAutoLaunchDialog: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
    onApplyCalibration: (RpmCalibration) -> Unit,
    onDismiss: () -> Unit
) {
    var dashRpmText by remember { mutableStateOf("750") }
    var scaleText by remember { mutableStateOf("%.4f".format(state.calibration.scale)) }
    var coldTempText by remember { mutableStateOf("22") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BinnacleChassis,
        titleContentColor = PhosphorGreen,
        textContentColor = PhosphorSoft,
        shape = ChamferOuter,
        title = {
            Text(
                "SWIFT 1.2 CALIBRATION",
                fontWeight = FontWeight.Black,
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Enter dash tach RPM (e.g. 750 at warm idle) and tap LOCK.",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = PhosphorDim
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = dashRpmText,
                        onValueChange = { dashRpmText = it },
                        label = { Text("Dash RPM", fontFamily = FontFamily.Monospace) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val target = dashRpmText.toDoubleOrNull()
                            val raw = state.rawRpmValue
                            if (target != null && target > 100 && raw != null && raw > 0) {
                                val lockedScale = (target / raw).coerceIn(0.05, 10.0)
                                onApplyCalibration(state.calibration.copy(scale = lockedScale))
                            }
                        },
                        shape = ChamferSmall,
                        colors = ButtonDefaults.buttonColors(containerColor = PhosphorGreen)
                    ) {
                        Text("LOCK", color = GlassRecess, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = scaleText,
                        onValueChange = { scaleText = it },
                        label = { Text("Scale", fontFamily = FontFamily.Monospace) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            scaleText.toDoubleOrNull()?.let { s ->
                                if (s > 0.01) onApplyCalibration(state.calibration.copy(scale = s))
                            }
                        },
                        shape = ChamferSmall
                    ) {
                        Text("SET", color = FrenchAmber, fontFamily = FontFamily.Monospace)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = onToggleEconomyUnit,
                        modifier = Modifier.weight(1f),
                        shape = ChamferSmall
                    ) {
                        Text(
                            if (preferKmPerL) "L/100km" else "km/L",
                            color = PhosphorGreen,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    OutlinedButton(
                        onClick = onResetTrip,
                        modifier = Modifier.weight(1f),
                        shape = ChamferSmall
                    ) {
                        Text(
                            "SAVE & RESET",
                            color = FrenchAmber,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // Thermal calibration: Bosch 0.75*A-48 vs OBD A-40 + Cold-Start Coolant Byte Matcher
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChamferSmall)
                        .background(GlassRecess)
                        .border(1.dp, LcdHairline, ChamferSmall)
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val cal = state.calibration
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "TEMP: B${cal.coolantByteIndex} (${if (cal.tempUseBoschScale) "0.75A-48" else "A-40"})",
                            color = PhosphorGreen,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        OutlinedButton(
                            onClick = {
                                onApplyCalibration(cal.copy(tempUseBoschScale = !cal.tempUseBoschScale))
                            },
                            shape = ChamferSmall
                        ) {
                            Text(
                                text = if (cal.tempUseBoschScale) "USE A-40" else "USE BOSCH",
                                color = FrenchAmber,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(17, 18, 21).forEach { idx ->
                            val preview = state.kwpBytes.getOrNull(idx)?.let { cal.decodeTempByte(it) }
                            val selected = cal.coolantByteIndex == idx
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(ChamferSmall)
                                    .background(if (selected) Color(0xFF142412) else BinnacleChassis)
                                    .border(1.dp, if (selected) PhosphorGreen else LcdHairline, ChamferSmall)
                                    .clickable { onApplyCalibration(cal.copy(coolantByteIndex = idx)) }
                                    .padding(vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "B$idx ${preview?.let { "${it}°" } ?: "--"}",
                                    color = if (selected) PhosphorGreen else PhosphorDim,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = coldTempText,
                            onValueChange = { coldTempText = it },
                            label = { Text("Cold °C", fontFamily = FontFamily.Monospace, fontSize = 10.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = {
                                val targetC = coldTempText.toIntOrNull()
                                val bytes = state.kwpBytes
                                if (targetC != null && bytes.size > 22) {
                                    // Scan candidate thermal bytes (skipping RPM bytes 23..24) for closest match
                                    var bestIdx = cal.coolantByteIndex
                                    var bestBosch = cal.tempUseBoschScale
                                    var bestErr = Int.MAX_VALUE
                                    for (i in 0 until min(bytes.size, 28)) {
                                        if (i == cal.byteIndex || i == cal.byteIndex + 1 || i == cal.throttleByteIndex) continue
                                        val b = bytes[i]
                                        if (b <= 5 || b >= 0xFE) continue
                                        for (useBosch in listOf(true, false)) {
                                            val dec = cal.copy(tempUseBoschScale = useBosch).decodeTempByte(b) ?: continue
                                            val err = kotlin.math.abs(dec - targetC)
                                            if (err < bestErr) {
                                                bestErr = err
                                                bestIdx = i
                                                bestBosch = useBosch
                                            }
                                        }
                                    }
                                    if (bestErr <= 8) {
                                        onApplyCalibration(cal.copy(coolantByteIndex = bestIdx, tempUseBoschScale = bestBosch))
                                    }
                                }
                            },
                            shape = ChamferSmall
                        ) {
                            Text("MATCH °C", color = PhosphorGreen, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChamferSmall)
                        .background(GlassRecess)
                        .border(
                            1.dp,
                            if (autoLaunchEnabled && !canDrawOverlays) AmberDim else LcdHairline,
                            ChamferSmall
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (autoLaunchEnabled) "AUTO-LAUNCH: ON" else "AUTO-LAUNCH: OFF",
                            color = if (autoLaunchEnabled) PhosphorGreen else PhosphorDim,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        val summary = if (autoLaunchTriggers.isEmpty()) {
                            "No Bluetooth trigger devices"
                        } else {
                            autoLaunchTriggers.joinToString(", ")
                        }
                        Text(
                            text = if (autoLaunchEnabled && !canDrawOverlays) "$summary · Grant BG perm" else summary,
                            color = if (autoLaunchEnabled && !canDrawOverlays) FrenchAmber else PhosphorDim,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(onClick = onOpenAutoLaunchDialog, shape = ChamferSmall) {
                        Text("EDIT BT", color = FrenchAmber, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChamferSmall)
                        .background(GlassRecess)
                        .border(1.dp, LcdHairline, ChamferSmall)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "93 INLAND: R%.2f/L".format(fuelPrice.zarPerLiter),
                            color = PhosphorGreen,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "${fuelPrice.effectiveDate} · ${fuelPrice.sourceLabel}",
                            color = PhosphorDim,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    OutlinedButton(onClick = onRefreshFuelPrice, shape = ChamferSmall) {
                        Text("SYNC 93", color = FrenchAmber, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChamferSmall)
                        .background(GlassRecess)
                        .border(1.dp, LcdHairline, ChamferSmall)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "APP v${updateState.currentVersion}",
                            color = PhosphorGreen,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = updateState.available?.let { "New: ${it.tagName}" } ?: "GitHub Releases",
                            color = if (updateState.available != null) FrenchAmber else PhosphorDim,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    OutlinedButton(onClick = onOpenUpdateDialog, shape = ChamferSmall) {
                        Text(
                            text = if (updateState.available != null) "UPDATE" else "CHECK UPD",
                            color = if (updateState.available != null) FrenchAmber else PhosphorGreen,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                if (state.vin.isNotEmpty() || state.ecuSoftware.isNotEmpty()) {
                    Text(
                        text = "VIN ${state.vin.ifEmpty { "--" }}\nECU ${state.ecuSoftware.ifEmpty { "--" }}",
                        color = PhosphorDim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                if (state.kwpBytes.isNotEmpty()) {
                    Text(
                        text = "2100: " + state.kwpBytes.take(28).joinToString(" ") { "%02X".format(it) },
                        color = PhosphorDim,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("DONE", color = PhosphorGreen, fontFamily = FontFamily.Monospace)
            }
        }
    )
}

@Composable
private fun AppUpdateDialog(
    updateState: AppUpdateState,
    onCheckAgain: () -> Unit,
    onDownloadInstall: () -> Unit,
    onDismiss: () -> Unit
) {
    val rel = updateState.available
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BinnacleChassis,
        titleContentColor = PhosphorGreen,
        textContentColor = PhosphorSoft,
        shape = ChamferOuter,
        title = {
            Text(
                text = "SOFTWARE UPDATE",
                fontWeight = FontWeight.Black,
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Installed: v${updateState.currentVersion}" +
                        if (rel != null) "  →  Latest: ${rel.tagName}" else "",
                    color = if (rel != null) FrenchAmber else PhosphorGreen,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )

                if (updateState.message.isNotEmpty()) {
                    Text(
                        text = updateState.message,
                        color = if (updateState.phase == UpdatePhase.ERROR) AlertVermilion else PhosphorDim,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                if (updateState.phase == UpdatePhase.CHECKING || updateState.phase == UpdatePhase.DOWNLOADING) {
                    if (updateState.phase == UpdatePhase.DOWNLOADING && updateState.downloadProgress > 0f) {
                        LinearProgressIndicator(
                            progress = { updateState.downloadProgress },
                            modifier = Modifier.fillMaxWidth().height(6.dp),
                            color = FrenchAmber,
                            trackColor = LcdGhost
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(6.dp),
                            color = PhosphorGreen,
                            trackColor = LcdGhost
                        )
                    }
                }

                if (rel != null) {
                    val sizeMb = if (rel.apkSizeBytes > 0L) " (%.1f MB)".format(rel.apkSizeBytes / 1_048_576.0) else ""
                    Text(
                        text = "${rel.apkName}$sizeMb",
                        color = PhosphorDim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = rel.releaseNotes.take(400),
                        color = PhosphorSoft,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        },
        confirmButton = {
            if (rel != null && updateState.phase != UpdatePhase.DOWNLOADING) {
                Button(
                    onClick = onDownloadInstall,
                    shape = ChamferSmall,
                    colors = ButtonDefaults.buttonColors(containerColor = PhosphorGreen)
                ) {
                    Text(
                        text = if (updateState.phase == UpdatePhase.READY_TO_INSTALL) "INSTALL NOW" else "DOWNLOAD & INSTALL",
                        color = GlassRecess,
                        fontWeight = FontWeight.Black,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            } else if (updateState.phase != UpdatePhase.CHECKING && updateState.phase != UpdatePhase.DOWNLOADING) {
                OutlinedButton(onClick = onCheckAgain, shape = ChamferSmall) {
                    Text("CHECK AGAIN", color = FrenchAmber, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("CLOSE", color = PhosphorDim, fontFamily = FontFamily.Monospace)
            }
        }
    )
}

@Composable
private fun AutoLaunchDialog(
    enabled: Boolean,
    triggers: List<String>,
    pairedDevices: List<PairedBtDevice>,
    canDrawOverlays: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleTrigger: (String) -> Unit,
    onAddCustomTrigger: (String) -> Unit,
    onRemoveTrigger: (String) -> Unit,
    onRefreshDevices: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onDismiss: () -> Unit
) {
    var customInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BinnacleChassis,
        titleContentColor = PhosphorGreen,
        textContentColor = PhosphorSoft,
        shape = ChamferOuter,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "BT AUTO-LAUNCH",
                    fontWeight = FontWeight.Black,
                    fontSize = 15.sp,
                    fontFamily = FontFamily.Monospace
                )
                IconButton(onClick = onRefreshDevices, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = FrenchAmber, modifier = Modifier.size(18.dp))
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Master ON/OFF switch row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChamferSmall)
                        .background(GlassRecess)
                        .border(1.dp, if (enabled) PhosphorGreen else LcdHairline, ChamferSmall)
                        .clickable { onToggleEnabled(!enabled) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (enabled) "AUTO-LAUNCH ENABLED" else "AUTO-LAUNCH DISABLED",
                            color = if (enabled) PhosphorGreen else PhosphorDim,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "Opens Swift OBD when any trigger device connects",
                            color = PhosphorDim,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        text = if (enabled) "[ON]" else "[OFF]",
                        color = if (enabled) PhosphorGreen else AlertVermilion,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Android Background Activity Permission banner (Display Over Other Apps)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ChamferSmall)
                        .background(if (canDrawOverlays) Color(0xFF0C180A) else Color(0xFF1A1408))
                        .border(1.dp, if (canDrawOverlays) PhosphorDim else FrenchAmber, ChamferSmall)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (canDrawOverlays) "BG LAUNCH: READY" else "BG LAUNCH: PERMISSION NEEDED",
                            color = if (canDrawOverlays) PhosphorGreen else FrenchAmber,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = if (canDrawOverlays) {
                                "Display-over-apps granted for hands-free open"
                            } else {
                                "Android requires 'Display over other apps' to open automatically in background"
                            },
                            color = PhosphorDim,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (!canDrawOverlays) {
                        OutlinedButton(onClick = onRequestOverlayPermission, shape = ChamferSmall) {
                            Text("GRANT", color = FrenchAmber, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }

                // Active Triggers Section
                Text(
                    text = "ACTIVE TRIGGERS (${triggers.size})",
                    color = FrenchAmber,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                if (triggers.isEmpty()) {
                    Text(
                        text = "None selected. Pick a paired device below or add a name.",
                        color = PhosphorDim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        triggers.forEach { trig ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(ChamferSmall)
                                    .background(Color(0xFF11200F))
                                    .border(1.dp, PhosphorGreen, ChamferSmall)
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = trig,
                                    color = PhosphorGreen,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "✕",
                                    color = AlertVermilion,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier
                                        .clickable { onRemoveTrigger(trig) }
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }

                // Paired Bluetooth Devices selector
                Text(
                    text = "PAIRED BLUETOOTH DEVICES",
                    color = PhosphorSoft,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                if (pairedDevices.isEmpty()) {
                    Text(
                        text = "No paired devices found yet. Pair DEH-S4250BT in Android Bluetooth settings.",
                        color = PhosphorDim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        pairedDevices.forEach { dev ->
                            val isSelected = triggers.any {
                                it.equals(dev.name, ignoreCase = true) ||
                                    it.equals(dev.address, ignoreCase = true)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(ChamferSmall)
                                    .background(if (isSelected) Color(0xFF122110) else GlassRecess)
                                    .border(1.dp, if (isSelected) PhosphorGreen else LcdHairline, ChamferSmall)
                                    .clickable { onToggleTrigger(dev.name) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = dev.name,
                                        color = if (isSelected) PhosphorGreen else PhosphorSoft,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = dev.address,
                                        color = PhosphorDim,
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Text(
                                    text = if (isSelected) "[✓]" else "[ ]",
                                    color = if (isSelected) PhosphorGreen else PhosphorDim,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }

                // Add custom BT device name or MAC
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = customInput,
                        onValueChange = { customInput = it },
                        label = { Text("Device name or MAC", fontFamily = FontFamily.Monospace, fontSize = 10.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val trimmed = customInput.trim()
                            if (trimmed.isNotEmpty()) {
                                onAddCustomTrigger(trimmed)
                                customInput = ""
                            }
                        },
                        shape = ChamferSmall,
                        colors = ButtonDefaults.buttonColors(containerColor = PhosphorGreen)
                    ) {
                        Text("ADD", color = GlassRecess, fontWeight = FontWeight.Black, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("DONE", color = PhosphorGreen, fontFamily = FontFamily.Monospace)
            }
        }
    )
}
