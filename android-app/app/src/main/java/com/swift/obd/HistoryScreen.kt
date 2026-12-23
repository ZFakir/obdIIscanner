package com.swift.obd

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private val HistChassis = Color(0xFF0A0C09)
private val HistGlass = Color(0xFF050805)
private val HistSurface = Color(0xFF0F140E)
private val HistHairline = Color(0xFF1E2D1E)
private val HistGreen = Color(0xFF7EFF55)
private val HistGreenSoft = Color(0xFF56C93E)
private val HistGreenDim = Color(0xFF476942)
private val HistAmber = Color(0xFFFFAE00)
private val HistAmberDim = Color(0xFF7A5612)
private val HistRed = Color(0xFFFF3319)
private val HistChamfer = CutCornerShape(8.dp)
private val HistChamferSm = CutCornerShape(4.dp)

private enum class RangeFilter(val label: String) {
    ALL("ALL"),
    TODAY("TODAY"),
    WEEK("7D"),
    MONTH("30D")
}

private enum class SortMode(val label: String) {
    NEWEST("NEW"),
    DISTANCE("DIST"),
    FUEL("FUEL"),
    COST("COST")
}

private enum class HistoryTab(val label: String) {
    TRIPS("TRIPS"),
    DATALOGS("DATALOGS")
}

@Composable
fun HistoryScreen(
    trips: List<TripRecord>,
    datalogStatus: DatalogStatus,
    preferKmPerL: Boolean,
    onBack: () -> Unit,
    onSaveActiveTrip: () -> Unit,
    onUpdateNote: (String, String) -> Unit,
    onDeleteTrip: (String) -> Unit,
    onToggleDatalog: (Boolean) -> Unit,
    onStartNewDatalog: () -> Unit,
    onShareDatalog: (File) -> Unit,
    onDeleteDatalog: (File) -> Unit,
    onScanEcuBlocks: () -> Unit
) {
    var activeTab by remember { mutableStateOf(HistoryTab.TRIPS) }
    var searchQuery by remember { mutableStateOf("") }
    var rangeFilter by remember { mutableStateOf(RangeFilter.ALL) }
    var sortMode by remember { mutableStateOf(SortMode.NEWEST) }
    var expandedId by remember { mutableStateOf<String?>(null) }
    var editingTrip by remember { mutableStateOf<TripRecord?>(null) }
    var deletingTrip by remember { mutableStateOf<TripRecord?>(null) }

    val dateDayFmt = remember { SimpleDateFormat("EEE dd MMM yyyy", Locale.getDefault()) }
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val isoFmt = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }

    val nowMs = System.currentTimeMillis()
    val filteredTrips = remember(trips, searchQuery, rangeFilter, sortMode) {
        val q = searchQuery.trim().lowercase(Locale.getDefault())
        val minTime = when (rangeFilter) {
            RangeFilter.ALL -> 0L
            RangeFilter.TODAY -> nowMs - 24L * 3600L * 1000L
            RangeFilter.WEEK -> nowMs - 7L * 24L * 3600L * 1000L
            RangeFilter.MONTH -> nowMs - 30L * 24L * 3600L * 1000L
        }
        val base = trips.filter { t ->
            if (t.startTimeMs < minTime) return@filter false
            if (q.isEmpty()) return@filter true
            val d1 = dateDayFmt.format(Date(t.startTimeMs)).lowercase(Locale.getDefault())
            val d2 = isoFmt.format(Date(t.startTimeMs))
            val tm = timeFmt.format(Date(t.startTimeMs))
            val searchable = "$d1 $d2 $tm ${t.note.lowercase(Locale.getDefault())} " +
                "${"%.1f".format(t.distanceKm)}km ${t.fuelUsedMl.roundToInt()}ml r${"%.2f".format(t.fuelCostZar)}"
            searchable.contains(q)
        }
        when (sortMode) {
            SortMode.NEWEST -> base.sortedByDescending { it.startTimeMs }
            SortMode.DISTANCE -> base.sortedByDescending { it.distanceKm }
            SortMode.FUEL -> base.sortedByDescending { it.fuelUsedMl }
            SortMode.COST -> base.sortedByDescending { it.fuelCostZar }
        }
    }

    val totalDist = filteredTrips.sumOf { it.distanceKm }
    val totalFuelMl = filteredTrips.sumOf { it.fuelUsedMl }
    val totalCost = filteredTrips.sumOf { it.fuelCostZar }
    val totalDurSec = filteredTrips.sumOf { it.durationSec }
    val totalIdleSec = filteredTrips.sumOf { it.idleTimeSec }
    val totalFuelL = totalFuelMl / 1000.0
    val aggEcon = if (totalDist >= 0.05 && totalFuelL > 0.001) {
        if (preferKmPerL) "${"%.1f".format(totalDist / totalFuelL)} km/L"
        else "${"%.1f".format((totalFuelL / totalDist) * 100.0)} L/100"
    } else "--"

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = HistChassis
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Top Bezel Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(HistChamferSm)
                    .background(HistSurface)
                    .border(1.dp, HistHairline, HistChamferSm)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = HistGreen,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Text(
                        text = "DRIVE LOG",
                        color = HistGreen,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.2.sp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (activeTab == HistoryTab.TRIPS) "${filteredTrips.size}/${trips.size}" else "${datalogStatus.files.size} CSV",
                        color = HistGreenDim,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                if (activeTab == HistoryTab.TRIPS) {
                    OutlinedButton(
                        onClick = onSaveActiveTrip,
                        shape = HistChamferSm,
                        modifier = Modifier.height(30.dp).padding(end = 4.dp)
                    ) {
                        Text(
                            text = "SAVE NOW",
                            color = HistAmber,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = onScanEcuBlocks,
                            shape = HistChamferSm,
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text(
                                text = "SCAN ECU",
                                color = HistAmber,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        OutlinedButton(
                            onClick = onStartNewDatalog,
                            shape = HistChamferSm,
                            modifier = Modifier.height(30.dp).padding(end = 4.dp)
                        ) {
                            Text(
                                text = "NEW CSV",
                                color = HistGreen,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            // Two-tab Citroën Selector: TRIPS | DATALOGS
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                HistoryTab.entries.forEach { tab ->
                    val selected = activeTab == tab
                    val label = if (tab == HistoryTab.DATALOGS && datalogStatus.enabled) {
                        "● ${tab.label} (${datalogStatus.files.size})"
                    } else {
                        "${tab.label} (${if (tab == HistoryTab.TRIPS) trips.size else datalogStatus.files.size})"
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(HistChamferSm)
                            .background(if (selected) HistGreen.copy(alpha = 0.14f) else HistGlass)
                            .border(1.dp, if (selected) HistGreen else HistHairline, HistChamferSm)
                            .clickable { activeTab = tab }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (selected) HistGreen else HistGreenDim,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            if (activeTab == HistoryTab.DATALOGS) {
                DatalogsPanel(
                    status = datalogStatus,
                    dateDayFmt = dateDayFmt,
                    timeFmt = timeFmt,
                    onToggleDatalog = onToggleDatalog,
                    onShareDatalog = onShareDatalog,
                    onDeleteDatalog = onDeleteDatalog,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            } else {
            // Search Bar
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = {
                    Text(
                        "Search date, day, note, km, cost...",
                        color = HistGreenDim,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null, tint = HistGreenSoft, modifier = Modifier.size(18.dp))
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear", tint = HistAmber, modifier = Modifier.size(16.dp))
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            // Filter & Sort Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RangeFilter.entries.forEach { rf ->
                    FilterChipBox(
                        label = rf.label,
                        selected = rangeFilter == rf,
                        accent = HistGreen,
                        onClick = { rangeFilter = rf }
                    )
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(18.dp)
                        .background(HistHairline)
                )
                SortMode.entries.forEach { sm ->
                    FilterChipBox(
                        label = sm.label,
                        selected = sortMode == sm,
                        accent = HistAmber,
                        onClick = { sortMode = sm }
                    )
                }
            }

            // Aggregate Summary Dashboard Panel
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(HistChamfer)
                    .background(HistGlass)
                    .border(1.dp, HistHairline, HistChamfer)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    SummaryCell(
                        label = "DIST",
                        value = "%.1f km".format(totalDist),
                        color = HistGreenSoft
                    )
                    SummaryCell(
                        label = "FUEL",
                        value = if (totalFuelMl < 1000.0) "${totalFuelMl.roundToInt()} mL" else "%.2f L".format(totalFuelL),
                        color = HistAmber
                    )
                    SummaryCell(
                        label = "COST",
                        value = "R%.2f".format(totalCost),
                        color = HistGreen
                    )
                }

                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(HistHairline))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val idlePct = if (totalDurSec > 0) ((totalIdleSec * 100) / totalDurSec).toInt() else 0
                    SummaryCell(
                        label = "TIME",
                        value = formatDuration(totalDurSec),
                        color = HistGreenSoft
                    )
                    SummaryCell(
                        label = "IDLE",
                        value = "${formatDuration(totalIdleSec)} ($idlePct%)",
                        color = HistAmber
                    )
                    SummaryCell(
                        label = "AVG",
                        value = aggEcon,
                        color = HistGreen
                    )
                }

                // Mini comparative fuel/distance bar chart across recent filtered trips
                if (filteredTrips.size >= 2) {
                    TripsOverviewBarChart(
                        trips = filteredTrips.take(14).reversed(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                    )
                }
            }

            // Trip List
            if (filteredTrips.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(HistChamfer)
                        .background(HistGlass)
                        .border(1.dp, HistHairline, HistChamfer),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (trips.isEmpty()) "NO TRIPS LOGGED YET" else "NO MATCHING TRIPS",
                            color = HistGreenDim,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = if (trips.isEmpty()) {
                                "Trips save automatically when you turn the car off or tap SAVE NOW."
                            } else {
                                "Try clearing search or switching range to ALL."
                            },
                            color = HistGreenDim,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    items(filteredTrips, key = { it.id }) { trip ->
                        TripHistoryCard(
                            trip = trip,
                            expanded = expandedId == trip.id,
                            preferKmPerL = preferKmPerL,
                            dateDayFmt = dateDayFmt,
                            timeFmt = timeFmt,
                            onToggleExpand = {
                                expandedId = if (expandedId == trip.id) null else trip.id
                            },
                            onEditNote = { editingTrip = trip },
                            onDelete = { deletingTrip = trip }
                        )
                    }
                }
            }
            }
        }
    }

    editingTrip?.let { trip ->
        var noteDraft by remember(trip.id) { mutableStateOf(trip.note) }
        AlertDialog(
            onDismissRequest = { editingTrip = null },
            containerColor = HistChassis,
            titleContentColor = HistGreen,
            textContentColor = HistGreenSoft,
            shape = HistChamfer,
            title = { Text("TRIP TAG / NOTE", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Black, fontSize = 14.sp) },
            text = {
                OutlinedTextField(
                    value = noteDraft,
                    onValueChange = { noteDraft = it },
                    label = { Text("e.g. Work commute, Highway", fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateNote(trip.id, noteDraft)
                    editingTrip = null
                }) {
                    Text("SAVE", color = HistGreen, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTrip = null }) {
                    Text("CANCEL", color = HistGreenDim, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }

    deletingTrip?.let { trip ->
        AlertDialog(
            onDismissRequest = { deletingTrip = null },
            containerColor = HistChassis,
            titleContentColor = HistRed,
            textContentColor = HistGreenSoft,
            shape = HistChamfer,
            title = { Text("DELETE TRIP?", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Black, fontSize = 14.sp) },
            text = {
                Text(
                    "Remove trip from ${dateDayFmt.format(Date(trip.startTimeMs))} (${"%.1f".format(trip.distanceKm)} km, R${"%.2f".format(trip.fuelCostZar)})?",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteTrip(trip.id)
                    deletingTrip = null
                }) {
                    Text("DELETE", color = HistRed, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingTrip = null }) {
                    Text("CANCEL", color = HistGreenDim, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }
}

@Composable
private fun DatalogsPanel(
    status: DatalogStatus,
    dateDayFmt: SimpleDateFormat,
    timeFmt: SimpleDateFormat,
    onToggleDatalog: (Boolean) -> Unit,
    onShareDatalog: (File) -> Unit,
    onDeleteDatalog: (File) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Recording Status & Toggle Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(HistChamfer)
                .background(HistGlass)
                .border(1.dp, if (status.enabled) HistGreenDim else HistHairline, HistChamfer)
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (status.enabled) "REC ACTIVE · ${status.activeRows} ROWS" else "RECORDING PAUSED",
                    color = if (status.enabled) HistGreen else HistAmber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = status.activeFileName ?: "Starts automatically on ECU connect",
                    color = HistGreenDim,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Captures raw CAN/KWP bytes, RTT ms, unfiltered vs displayed RPM, temps & glitches.",
                    color = HistGreenDim,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = { onToggleDatalog(!status.enabled) },
                shape = HistChamferSm
            ) {
                Text(
                    text = if (status.enabled) "PAUSE" else "REC",
                    color = if (status.enabled) HistAmber else HistGreen,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        if (status.files.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(HistChamfer)
                    .background(HistGlass)
                    .border(1.dp, HistHairline, HistChamfer),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "NO CSV DATALOGS YET — CONNECT TO CAR TO RECORD",
                    color = HistGreenDim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(status.files, key = { it.file.absolutePath }) { info ->
                    val sizeStr = if (info.sizeBytes < 1024L) {
                        "${info.sizeBytes} B"
                    } else if (info.sizeBytes < 1024L * 1024L) {
                        "%.1f KB".format(info.sizeBytes / 1024.0)
                    } else {
                        "%.2f MB".format(info.sizeBytes / (1024.0 * 1024.0))
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(HistChamfer)
                            .background(if (info.isActive) HistSurface else HistGlass)
                            .border(1.dp, if (info.isActive) HistGreen else HistHairline, HistChamfer)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = info.name,
                                    color = if (info.isActive) HistGreen else HistGreenSoft,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (info.isActive) {
                                    Text(
                                        text = "LIVE",
                                        color = HistAmber,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Black,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                            Text(
                                text = "${dateDayFmt.format(Date(info.lastModifiedMs))} ${timeFmt.format(Date(info.lastModifiedMs))} · $sizeStr",
                                color = HistGreenDim,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { onShareDatalog(info.file) }, modifier = Modifier.size(34.dp)) {
                                Icon(
                                    Icons.Default.Share,
                                    contentDescription = "Share CSV",
                                    tint = HistGreen,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(onClick = { onDeleteDatalog(info.file) }, modifier = Modifier.size(34.dp)) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Delete CSV",
                                    tint = HistRed,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChipBox(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(HistChamferSm)
            .background(if (selected) accent.copy(alpha = 0.16f) else HistGlass)
            .border(1.dp, if (selected) accent else HistHairline, HistChamferSm)
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = if (selected) accent else HistGreenDim,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun SummaryCell(label: String, value: String, color: Color) {
    Column {
        Text(
            text = label,
            color = HistGreenDim,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = value,
            color = color,
            fontSize = 13.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun TripsOverviewBarChart(
    trips: List<TripRecord>,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val maxFuel = trips.maxOfOrNull { it.fuelUsedMl }?.coerceAtLeast(1.0) ?: 1.0
        val maxDist = trips.maxOfOrNull { it.distanceKm }?.coerceAtLeast(0.1) ?: 0.1
        val count = trips.size
        val slotW = size.width / count.toFloat()
        val barW = (slotW * 0.34f).coerceAtLeast(3.dp.toPx())

        drawLine(
            color = HistHairline,
            start = Offset(0f, size.height - 1f),
            end = Offset(size.width, size.height - 1f),
            strokeWidth = 1.dp.toPx()
        )

        trips.forEachIndexed { i, t ->
            val xBase = i * slotW + slotW * 0.14f
            val fH = ((t.fuelUsedMl / maxFuel) * (size.height - 4.dp.toPx())).toFloat().coerceAtLeast(2.dp.toPx())
            val dH = ((t.distanceKm / maxDist) * (size.height - 4.dp.toPx())).toFloat().coerceAtLeast(2.dp.toPx())

            drawRect(
                color = HistAmber,
                topLeft = Offset(xBase, size.height - fH),
                size = Size(barW, fH)
            )
            drawRect(
                color = HistGreenSoft,
                topLeft = Offset(xBase + barW + 2.dp.toPx(), size.height - dH),
                size = Size(barW, dH)
            )
        }
    }
}

@Composable
private fun TripHistoryCard(
    trip: TripRecord,
    expanded: Boolean,
    preferKmPerL: Boolean,
    dateDayFmt: SimpleDateFormat,
    timeFmt: SimpleDateFormat,
    onToggleExpand: () -> Unit,
    onEditNote: () -> Unit,
    onDelete: () -> Unit
) {
    val econStr = if (preferKmPerL) {
        trip.avgKmPerL?.let { "%.1f km/L".format(it) } ?: "--"
    } else {
        trip.avgL100km?.let { "%.1f L/100".format(it) } ?: "--"
    }
    val fuelStr = if (trip.fuelUsedMl < 100.0) {
        "%.1f mL".format(trip.fuelUsedMl)
    } else {
        "${trip.fuelUsedMl.roundToInt()} mL"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(HistChamfer)
            .background(if (expanded) HistSurface else HistGlass)
            .border(1.dp, if (expanded) HistGreenDim else HistHairline, HistChamfer)
            .clickable { onToggleExpand() }
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Header Row: Date/Time + Duration + Note
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${dateDayFmt.format(Date(trip.startTimeMs))} · ${timeFmt.format(Date(trip.startTimeMs))}–${timeFmt.format(Date(trip.endTimeMs))}",
                    color = HistGreenSoft,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (trip.note.isNotEmpty()) {
                    Text(
                        text = "# ${trip.note}",
                        color = HistAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                text = formatDuration(trip.durationSec),
                color = HistGreenDim,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        // Core Metrics Row: Distance · Fuel (mL) · Cost (ZAR) · Economy
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "%.2f km".format(trip.distanceKm),
                color = HistGreen,
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = fuelStr,
                color = HistAmber,
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = "R%.2f".format(trip.fuelCostZar),
                color = HistGreen,
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = econStr,
                color = HistGreenSoft,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        if (expanded) {
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(HistHairline))

            // Dual-trace RPM (green) + Speed (amber) phosphor sparkline
            if (trip.rpmSparkline.size >= 2) {
                TripProfileSparkline(
                    rpmPoints = trip.rpmSparkline,
                    speedPoints = trip.speedSparkline,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .clip(HistChamferSm)
                        .background(HistGlass)
                        .border(1.dp, HistHairline, HistChamferSm)
                        .padding(4.dp)
                )
            }

            val driveSec = (trip.durationSec - trip.idleTimeSec).coerceAtLeast(0L)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                DetailMini("DRIVE", formatDuration(driveSec), HistGreenSoft)
                DetailMini("IDLE", formatDuration(trip.idleTimeSec), HistAmber)
                DetailMini("AVG/MAX SPD", "${trip.avgSpeedKmh.roundToInt()}/${trip.maxSpeedKmh.roundToInt()} km/h", HistAmber)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                DetailMini("AVG/PK RPM", "${trip.avgRpm}/${trip.peakRpm}", HistGreen)
                DetailMini("MAX TEMP", "${trip.maxCoolantTempC ?: "--"}° / ${trip.maxEngineTempC ?: "--"}°", HistGreenSoft)
                DetailMini("93 RATE", "R%.2f/L".format(trip.fuelPriceZarPerL), HistGreenDim)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onEditNote) {
                    Icon(Icons.Default.Edit, contentDescription = null, tint = HistAmber, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("TAG", color = HistAmber, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
                TextButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = null, tint = HistRed, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("DELETE", color = HistRed, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun DetailMini(label: String, value: String, color: Color) {
    Column {
        Text(label, color = HistGreenDim, fontSize = 8.sp, fontFamily = FontFamily.Monospace)
        Text(value, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun TripProfileSparkline(
    rpmPoints: List<Int>,
    speedPoints: List<Int>,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val maxRpm = max(2500, rpmPoints.maxOrNull() ?: 2500).toFloat()
        val maxSpd = max(40, speedPoints.maxOrNull() ?: 40).toFloat()

        fun drawTrace(pts: List<Int>, maxVal: Float, color: Color, strokeW: Float) {
            if (pts.size < 2) return
            val path = Path()
            pts.forEachIndexed { idx, v ->
                val x = (idx.toFloat() / (pts.size - 1).toFloat()) * w
                val y = h - (v.toFloat() / maxVal).coerceIn(0.04f, 0.96f) * h
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round))
        }

        drawTrace(rpmPoints, maxRpm, HistGreen, 1.8.dp.toPx())
        if (speedPoints.size >= 2) {
            drawTrace(speedPoints, maxSpd, HistAmber.copy(alpha = 0.85f), 1.4.dp.toPx())
        }
    }
}

private fun formatDuration(totalSec: Long): String {
    val s = totalSec.coerceAtLeast(0L)
    val hrs = s / 3600
    val mins = (s % 3600) / 60
    val secs = s % 60
    return when {
        hrs > 0 -> "${hrs}h ${mins}m"
        mins > 0 -> "${mins}m ${secs}s"
        else -> "${secs}s"
    }
}
