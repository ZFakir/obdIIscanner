package com.swift.obd

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.PlayArrow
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val BgCanvas = Color(0xFF090C12)
private val BgSurface = Color(0xFF111622)
private val BgElevated = Color(0xFF171E2E)
private val BorderSubtle = Color(0x2694A3B8)
private val TextPrimary = Color(0xFFF1F5F9)
private val TextSecondary = Color(0xFF94A3B8)
private val TextMuted = Color(0xFF64748B)
private val AccentCyan = Color(0xFF22D3EE)
private val AccentBlue = Color(0xFF3B82F6)
private val AccentEmerald = Color(0xFF10B981)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)

@Composable
fun DashboardScreen(
    state: TelemetryState,
    pairedDevices: List<PairedBtDevice>,
    preferKmPerL: Boolean,
    onToggleEconomyUnit: () -> Unit,
    onRefreshDevices: () -> Unit,
    onConnectDevice: (PairedBtDevice) -> Unit,
    onStartDemo: () -> Unit,
    onDisconnect: () -> Unit,
    onResetTrip: () -> Unit,
    onUpdateCalibration: (RpmCalibration) -> Unit
) {
    var showDevicePicker by remember { mutableStateOf(false) }
    var showCalibrationDialog by remember { mutableStateOf(false) }

    val isLive = state.connectionState in setOf(
        ConnectionState.LIVE_OBD,
        ConnectionState.LIVE_KWP2000,
        ConnectionState.DEMO
    )
    val isRedline = state.rpm >= SwiftSpecs.REDLINE_RPM
    val bgTint = if (isRedline) Color(0xFF1A090C) else BgCanvas

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = bgTint
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Top bar
            TopHeaderBar(
                state = state,
                isLive = isLive,
                onOpenBluetooth = {
                    onRefreshDevices()
                    showDevicePicker = true
                },
                onStartDemo = onStartDemo,
                onOpenSettings = { showCalibrationDialog = true }
            )

            // Hero 2022 Suzuki Swift 1.2 Tachometer Card
            TachometerCard(state = state)

            // Row 1: Coolant Temp & Engine Temp
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val coolantColor = when {
                    state.coolantTempC == null -> TextSecondary
                    state.coolantTempC >= 102 -> AccentRed
                    state.coolantTempC < 65 -> AccentBlue
                    else -> AccentEmerald
                }
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "COOLANT TEMP",
                    value = state.coolantTempC?.let { "$it °C" } ?: "-- °C",
                    subtitle = state.tempSourceLabel,
                    valueColor = coolantColor,
                    progress = state.coolantTempC?.let { ((it - 40f) / 80f).coerceIn(0f, 1f) }
                )

                val engColor = when {
                    state.engineTempC == null -> TextSecondary
                    state.engineTempC >= 108 -> AccentRed
                    state.engineTempC < 65 -> AccentBlue
                    else -> AccentCyan
                }
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "ENGINE TEMP",
                    value = state.engineTempC?.let { "$it °C" } ?: "-- °C",
                    subtitle = if (state.connectionState == ConnectionState.LIVE_KWP2000) "ECU 21 00 (B17)" else state.tempSourceLabel,
                    valueColor = engColor,
                    progress = state.engineTempC?.let { ((it - 40f) / 85f).coerceIn(0f, 1f) }
                )
            }

            // Row 2: Throttle Position (full-width live bar)
            ThrottleCard(state = state)

            // Row 3: Fuel Consumption (L/h) & Fuel Economy (L/100km or km/L)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "FUEL CONSUMPTION",
                    value = state.fuelConsumptionLh?.let { "%.2f L/h".format(it) } ?: "-- L/h",
                    subtitle = "Trip: %.2f L • ${state.fuelSourceLabel}".format(state.tripFuelLiters),
                    valueColor = AccentAmber,
                    progress = state.fuelConsumptionLh?.let { (it / 16.0).toFloat().coerceIn(0f, 1f) }
                )

                val econPrimary = if (preferKmPerL) {
                    state.fuelEconomyKmPerL?.let { "%.1f km/L".format(it) } ?: "IDLE"
                } else {
                    state.fuelEconomyL100km?.let { "%.1f L/100".format(it) } ?: "IDLE"
                }
                val econSecondary = if (preferKmPerL) {
                    val avg = state.tripAvgKmPerL?.let { "Avg %.1f km/L".format(it) } ?: "Avg --"
                    "$avg • ${state.speedKmh.toInt()} km/h"
                } else {
                    val avg = state.tripAvgL100km?.let { "Avg %.1f L/100".format(it) } ?: "Avg --"
                    "$avg • ${state.speedKmh.toInt()} km/h"
                }
                MetricCard(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onToggleEconomyUnit() },
                    title = if (preferKmPerL) "FUEL ECONOMY (km/L)" else "FUEL ECONOMY (L/100km)",
                    value = econPrimary,
                    subtitle = "$econSecondary (${state.speedSourceLabel})",
                    valueColor = AccentEmerald,
                    progress = null
                )
            }

            // Row 4: Trip Summary + Battery Voltage & DTC Status
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val voltColor = when {
                    state.voltage == null -> TextSecondary
                    state.voltage >= 13.0 -> AccentEmerald
                    state.voltage >= 12.0 -> AccentAmber
                    else -> AccentRed
                }
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "BATTERY / ALT",
                    value = state.voltage?.let { "%.1f V".format(it) } ?: "-- V",
                    subtitle = if ((state.voltage ?: 0.0) >= 13.0) "Charging OK" else "Resting / Off",
                    valueColor = voltColor,
                    progress = null
                )

                val dtcText = when (state.dtcCount) {
                    null -> "--"
                    0 -> "0 Clear"
                    else -> "${state.dtcCount} Faults"
                }
                val dtcColor = when (state.dtcCount) {
                    null -> TextSecondary
                    0 -> AccentEmerald
                    else -> AccentRed
                }
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "TRIP / FAULT CODES",
                    value = dtcText,
                    subtitle = "Dist: %.2f km • Tap tune to reset".format(state.tripDistanceKm),
                    valueColor = dtcColor,
                    progress = null
                )
            }

            // Vehicle Identity Footer
            if (state.vin.isNotEmpty() || state.ecuSoftware.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(BgSurface)
                        .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                        .padding(12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "VIN: ${state.vin.ifEmpty { "--" }}  •  ${state.protocolLabel}",
                            color = TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "ECU: ${state.ecuSoftware.ifEmpty { "--" }}  •  ${"%.1f".format(state.sampleHz)} Hz",
                            color = TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }

    if (showDevicePicker) {
        BluetoothPickerDialog(
            pairedDevices = pairedDevices,
            isLive = isLive,
            onDismiss = { showDevicePicker = false },
            onRefresh = onRefreshDevices,
            onSelect = {
                showDevicePicker = false
                onConnectDevice(it)
            },
            onDisconnect = {
                showDevicePicker = false
                onDisconnect()
            },
            onStartDemo = {
                showDevicePicker = false
                onStartDemo()
            }
        )
    }

    if (showCalibrationDialog) {
        CalibrationDialog(
            state = state,
            preferKmPerL = preferKmPerL,
            onToggleEconomyUnit = onToggleEconomyUnit,
            onResetTrip = onResetTrip,
            onApplyCalibration = {
                onUpdateCalibration(it)
                showCalibrationDialog = false
            },
            onDismiss = { showCalibrationDialog = false }
        )
    }
}

@Composable
private fun TopHeaderBar(
    state: TelemetryState,
    isLive: Boolean,
    onOpenBluetooth: () -> Unit,
    onStartDemo: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val dotColor = when (state.connectionState) {
        ConnectionState.LIVE_OBD, ConnectionState.LIVE_KWP2000 -> AccentEmerald
        ConnectionState.DEMO -> AccentCyan
        ConnectionState.CONNECTING -> AccentAmber
        ConnectionState.ERROR -> AccentRed
        ConnectionState.DISCONNECTED -> TextMuted
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(BgSurface)
            .border(1.dp, BorderSubtle, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = "2022 Swift 1.2 OBD",
                    color = TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = state.statusMessage,
                color = TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!isLive) {
                IconButton(onClick = onStartDemo) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "Demo Mode", tint = AccentCyan)
                }
            }
            IconButton(onClick = onOpenBluetooth) {
                Icon(
                    imageVector = if (isLive) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                    contentDescription = "Connect Bluetooth OBDII",
                    tint = if (isLive) AccentEmerald else AccentCyan
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Tune, contentDescription = "Calibration & Settings", tint = TextPrimary)
            }
        }
    }
}

@Composable
private fun TachometerCard(state: TelemetryState) {
    val animatedRpm by animateFloatAsState(
        targetValue = state.rpm.toFloat().coerceIn(0f, SwiftSpecs.MAX_RPM.toFloat()),
        animationSpec = tween(durationMillis = 160),
        label = "rpmAnim"
    )

    val zoneColor = when {
        state.rpm >= SwiftSpecs.REDLINE_RPM -> AccentRed
        state.rpm >= SwiftSpecs.SHIFT_WARN_RPM -> AccentAmber
        state.rpm in SwiftSpecs.IDLE_MIN_RPM..SwiftSpecs.IDLE_MAX_RPM -> AccentEmerald
        else -> AccentCyan
    }
    val zoneLabel = when {
        state.rpm >= SwiftSpecs.REV_LIMIT_RPM -> "REV LIMITER!"
        state.rpm >= SwiftSpecs.REDLINE_RPM -> "REDLINE • SHIFT!"
        state.rpm >= SwiftSpecs.SHIFT_WARN_RPM -> "SHIFT ZONE"
        state.rpm in SwiftSpecs.IDLE_MIN_RPM..SwiftSpecs.IDLE_MAX_RPM -> "WARM IDLE (K12M)"
        else -> "RPM • 0–8000"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(BgSurface)
            .border(1.dp, BorderSubtle, RoundedCornerShape(18.dp))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.86f)
                .aspectRatio(1.32f),
            contentAlignment = Alignment.BottomCenter
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val diameter = size.minDimension * 0.94f
                val radius = diameter / 2f
                val cx = size.width / 2f
                val cy = size.height * 0.68f
                val topLeft = Offset(cx - radius, cy - radius)
                val arcSize = Size(diameter, diameter)

                val startDeg = 145f
                val sweepTotal = 250f
                val strokeW = 18.dp.toPx()

                fun rpmToSweep(rpmVal: Float): Float =
                    (rpmVal / SwiftSpecs.MAX_RPM.toFloat()).coerceIn(0f, 1f) * sweepTotal

                // Base track
                drawArc(
                    color = Color(0xFF1E293B),
                    startAngle = startDeg,
                    sweepAngle = sweepTotal,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )

                // Swift 1.2 Idle Band (650 - 800 RPM)
                drawArc(
                    color = Color(0x6610B981),
                    startAngle = startDeg + rpmToSweep(SwiftSpecs.IDLE_MIN_RPM.toFloat()),
                    sweepAngle = rpmToSweep((SwiftSpecs.IDLE_MAX_RPM - SwiftSpecs.IDLE_MIN_RPM).toFloat()),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Butt)
                )

                // Shift Warning (5200 - 6000)
                drawArc(
                    color = Color(0x4DF59E0B),
                    startAngle = startDeg + rpmToSweep(SwiftSpecs.SHIFT_WARN_RPM.toFloat()),
                    sweepAngle = rpmToSweep((SwiftSpecs.REDLINE_RPM - SwiftSpecs.SHIFT_WARN_RPM).toFloat()),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Butt)
                )

                // Redline (6000 - 8000)
                drawArc(
                    color = Color(0x66EF4444),
                    startAngle = startDeg + rpmToSweep(SwiftSpecs.REDLINE_RPM.toFloat()),
                    sweepAngle = rpmToSweep((SwiftSpecs.MAX_RPM - SwiftSpecs.REDLINE_RPM).toFloat()),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Butt)
                )

                // Active RPM Arc
                val activeSweep = rpmToSweep(animatedRpm).coerceAtLeast(1.5f)
                drawArc(
                    brush = Brush.horizontalGradient(
                        listOf(AccentEmerald, AccentCyan, AccentBlue, AccentAmber, AccentRed)
                    ),
                    startAngle = startDeg,
                    sweepAngle = activeSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )

                // Tick marks every 500 RPM
                for (r in 0..SwiftSpecs.MAX_RPM step 500) {
                    val isMajor = r % 1000 == 0
                    val deg = startDeg + rpmToSweep(r.toFloat())
                    val rad = deg * PI / 180.0
                    val innerR = radius - strokeW * 0.55f
                    val tickLen = if (isMajor) 14.dp.toPx() else 8.dp.toPx()
                    val p1 = Offset(cx + (innerR * cos(rad)).toFloat(), cy + (innerR * sin(rad)).toFloat())
                    val p2 = Offset(cx + ((innerR - tickLen) * cos(rad)).toFloat(), cy + ((innerR - tickLen) * sin(rad)).toFloat())
                    drawLine(
                        color = if (r >= SwiftSpecs.REDLINE_RPM) AccentRed else if (isMajor) Color(0xFFCBD5E1) else Color(0xFF475569),
                        start = p1,
                        end = p2,
                        strokeWidth = if (isMajor) 2.5.dp.toPx() else 1.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                // Needle
                val needleDeg = startDeg + rpmToSweep(animatedRpm)
                val nRad = needleDeg * PI / 180.0
                val tipR = radius - strokeW * 0.45f
                val tip = Offset(cx + (tipR * cos(nRad)).toFloat(), cy + (tipR * sin(nRad)).toFloat())
                drawLine(
                    color = Color(0xFFF8FAFC),
                    start = Offset(cx, cy),
                    end = tip,
                    strokeWidth = 3.5.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(color = BgCanvas, radius = 9.dp.toPx(), center = Offset(cx, cy))
                drawCircle(
                    color = zoneColor,
                    radius = 9.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.5.dp.toPx())
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = state.rpm.toString(),
                    color = zoneColor,
                    fontSize = 44.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = zoneLabel,
                    color = TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MiniStat(Modifier.weight(1f), "MIN", if (state.minRpm > 0) "${state.minRpm}" else "--", TextPrimary)
            MiniStat(Modifier.weight(1f), "PEAK", if (state.peakRpm > 0) "${state.peakRpm}" else "--", AccentAmber)
            MiniStat(Modifier.weight(1f), "SPEED", "${state.speedKmh.toInt()} km/h", AccentCyan)
        }
    }
}

@Composable
private fun MiniStat(modifier: Modifier, label: String, value: String, color: Color) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(BgElevated)
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = label, color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Text(text = value, color = color, fontSize = 15.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun ThrottleCard(state: TelemetryState) {
    val pct = state.throttlePct ?: 0.0
    val barColor = when {
        pct >= 75.0 -> AccentRed
        pct >= 40.0 -> AccentAmber
        else -> AccentCyan
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(BgSurface)
            .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("THROTTLE POSITION", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(state.throttleSourceLabel, color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            }
            Text(
                text = state.throttlePct?.let { "%.0f %%".format(it) } ?: "-- %",
                color = barColor,
                fontSize = 24.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace
            )
        }
        LinearProgressIndicator(
            progress = { (pct / 100.0).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(99.dp)),
            color = barColor,
            trackColor = Color(0xFF1E293B)
        )
    }
}

@Composable
private fun MetricCard(
    modifier: Modifier,
    title: String,
    value: String,
    subtitle: String,
    valueColor: Color,
    progress: Float?
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(BgSurface)
            .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
            .padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(text = title, color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(
            text = value,
            color = valueColor,
            fontSize = 22.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1
        )
        if (progress != null) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(99.dp)),
                color = valueColor,
                trackColor = Color(0xFF1E293B)
            )
        }
        Text(
            text = subtitle,
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun BluetoothPickerDialog(
    pairedDevices: List<PairedBtDevice>,
    isLive: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (PairedBtDevice) -> Unit,
    onDisconnect: () -> Unit,
    onStartDemo: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgSurface,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Select Paired OBD-II", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = AccentCyan)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pairedDevices.isEmpty()) {
                    Text(
                        "No paired Bluetooth devices found. Pair 'OBDII' (PIN 1234 or 0000) in Android Bluetooth Settings first, then tap Refresh.",
                        fontSize = 13.sp
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.height(220.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(pairedDevices) { dev ->
                            val isObd = dev.name.uppercase().contains("OBD") || dev.name.uppercase().contains("ELM")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isObd) Color(0x2222D3EE) else BgElevated)
                                    .border(
                                        1.dp,
                                        if (isObd) AccentCyan else BorderSubtle,
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onSelect(dev) }
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(dev.name, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text(dev.address, color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                }
                                if (isObd) {
                                    Text("OBD", color = AccentCyan, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onStartDemo, modifier = Modifier.weight(1f)) {
                        Text("Demo Mode", color = AccentCyan)
                    }
                    if (isLive) {
                        OutlinedButton(onClick = onDisconnect, modifier = Modifier.weight(1f)) {
                            Text("Disconnect", color = AccentRed)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = TextSecondary) }
        }
    )
}

@Composable
private fun CalibrationDialog(
    state: TelemetryState,
    preferKmPerL: Boolean,
    onToggleEconomyUnit: () -> Unit,
    onResetTrip: () -> Unit,
    onApplyCalibration: (RpmCalibration) -> Unit,
    onDismiss: () -> Unit
) {
    var dashRpmText by remember { mutableStateOf("750") }
    var scaleText by remember { mutableStateOf("%.4f".format(state.calibration.scale)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgSurface,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = { Text("Swift 1.2 Calibration & Trip", fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Match Dash Tach: enter what your Swift's cluster tachometer currently reads (e.g., 750 at warm idle), then tap Lock Scale.",
                    fontSize = 12.sp
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = dashRpmText,
                        onValueChange = { dashRpmText = it },
                        label = { Text("Dash RPM") },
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
                        colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald)
                    ) {
                        Text("Lock Scale", color = BgCanvas, fontWeight = FontWeight.Bold)
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = scaleText,
                        onValueChange = { scaleText = it },
                        label = { Text("Scale Factor") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        scaleText.toDoubleOrNull()?.let { s ->
                            if (s > 0.01) onApplyCalibration(state.calibration.copy(scale = s))
                        }
                    }) {
                        Text("Apply", color = AccentCyan)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onToggleEconomyUnit, modifier = Modifier.weight(1f)) {
                        Text(if (preferKmPerL) "Switch to L/100km" else "Switch to km/L", color = AccentCyan, fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = onResetTrip, modifier = Modifier.weight(1f)) {
                        Text("Reset Trip", color = AccentAmber, fontSize = 12.sp)
                    }
                }

                if (state.kwpBytes.isNotEmpty()) {
                    Text(
                        text = "Raw 2100: " + state.kwpBytes.take(28).joinToString(" ") { "%02X".format(it) },
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done", color = AccentCyan) }
        }
    )
}
