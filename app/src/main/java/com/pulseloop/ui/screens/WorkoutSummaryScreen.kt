package com.pulseloop.ui.screens

import com.pulseloop.ui.i18n.trf
import com.pulseloop.ui.components.PulseButtonStyle
import com.pulseloop.ui.components.PulseButton

import com.pulseloop.ui.i18n.tr

import android.content.res.Configuration
import com.pulseloop.ui.theme.dither
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pulseloop.data.PulseLoopDatabase
import com.pulseloop.data.entity.ActivityGpsPointEntity
import com.pulseloop.data.entity.ActivitySessionEntity
import com.pulseloop.service.ActivityAggregates
import com.pulseloop.service.ActivityTrackingProfile
import com.pulseloop.service.RouteDistanceEngine
import com.pulseloop.settings.ApiKeyStore
import com.pulseloop.settings.UnitConverter
import com.pulseloop.settings.UnitSystem
import com.pulseloop.ui.components.ActivityMeta
import com.pulseloop.ui.components.WorkoutMapView
import com.pulseloop.ui.theme.PulseColors
import com.pulseloop.ui.calm.Look
import com.pulseloop.ui.calm.lookCard
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Finished-workout summary — ported from RecordSummaryComponents.swift (WorkoutMetricsSections):
 * hero header (icon circle + type + date range), the 3-column hero band (distance/duration/pace
 * for GPS workouts; duration/active-min/calories indoors), a secondary stat grid, the GPS route
 * (Canvas polyline — Android divergence, no map SDK), and per-km splits with relative pace bars.
 */
@Composable
fun WorkoutSummaryScreen(
    sessionId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val db = remember { PulseLoopDatabase.getInstance(context) }
    // remember{}: the ApiKeyStore constructor does Keystore + encrypted-prefs I/O — too
    // expensive to repeat on every recomposition.
    val units = remember { ApiKeyStore(context) }.resolvedUnitSystem
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf<ActivitySessionEntity?>(null) }
    // Separate from `session == null`, which is also the state while the first load runs.
    var loaded by remember { mutableStateOf(false) }
    var points by remember { mutableStateOf<List<ActivityGpsPointEntity>>(emptyList()) }
    var hrSamples by remember { mutableStateOf<List<com.pulseloop.service.WorkoutHeart.Sample>>(emptyList()) }
    /** The app whose heart rate this workout shows, when it isn't the ring's (an `hc-` workout). */
    var heartSource by remember { mutableStateOf<String?>(null) }
    /** The app whose calories, steps and SpO₂ this workout shows, when it isn't the ring's. */
    var figureSource by remember { mutableStateOf<String?>(null) }
    var profile by remember { mutableStateOf<com.pulseloop.data.entity.UserProfileEntity?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var confirmDelete by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    // Set when applyEdit refuses the save, so the sheet says so instead of silently staying open.
    var editError by remember { mutableStateOf<String?>(null) }

    // Windowed to [startedAt, endedAt] so a post-finish edit excludes out-of-window route points
    // from the map/splits too (inert for unedited sessions — every point lies inside the recorded
    // span), matching the same windowing `ActivityAggregates.recompute` applies to the session's
    // distance itself (iOS #57c RecordSummaryComponents.swift comment).
    suspend fun reload() {
        val loaded = db.activitySessionDao().byId(sessionId)
        session = loaded
        points = if (loaded == null) emptyList() else {
            val end = loaded.endedAt ?: System.currentTimeMillis()
            db.activityGpsPointDao().forSession(sessionId)
                .filter { it.accepted && it.timestamp in loaded.startedAt..end }
                .sortedBy { it.timestamp }
        }
        hrSamples = if (loaded == null) emptyList() else db.measurementDao()
            .range(com.pulseloop.ring.MeasurementKind.HEART_RATE.name, loaded.startedAt, loaded.endedAt ?: System.currentTimeMillis())
            .map { com.pulseloop.service.WorkoutHeart.Sample(it.timestamp, it.value) }
        // A workout another device recorded shows that device's own figures (heart rate, calories,
        // steps, distance, SpO₂), and the stored session is brought in line (the list row reads it).
        val device = loaded?.endedAt?.let { end ->
            com.pulseloop.service.OtherDeviceWorkouts.recorded(context, loaded.id, loaded.startedAt, end)
        }
        heartSource = device?.takeIf { it.heart.isNotEmpty() }?.app
        figureSource = device?.takeIf { it.totalKcal != null || it.activeKcal != null || it.steps != null || it.spo2.isNotEmpty() }?.app
        if (loaded != null && device != null) {
            if (device.heart.isNotEmpty()) hrSamples = device.heart
            val rescored = com.pulseloop.service.OtherDeviceWorkouts.rescored(context, db, loaded, device)
            if (rescored != null && rescored != loaded) { db.activitySessionDao().upsert(rescored); session = rescored }
        }
        profile = db.userProfileDao().get()
    }

    LaunchedEffect(sessionId) { reload(); loaded = true }

    val s = session ?: run {
        if (loaded) MissingWorkout(onBack) else Box(Modifier.fillMaxSize().background(Look.page))
        return
    }
    // Duration excludes pauses and is clamped at 0 (iOS clamps in ActivityMeta.duration's
    // caller) — an over-long pause total must never render a negative hero.
    val durationSec = s.endedAt?.let { maxOf(0, ((it - s.startedAt) / 1000.0 - s.totalPauseSeconds).toInt()) }

    val is24h = android.text.format.DateFormat.is24HourFormat(context)

    com.pulseloop.ui.calm.CalmTypography(enabled = Look.calm) {
    Column(Modifier.fillMaxSize().background(Look.page)) {
    // The shared pushed-screen bar (was a hand-rolled row of circles): Back, then the screen's
    // own actions on the trailing edge.
    com.pulseloop.ui.components.PulseTopBar(title = tr("Workout"), onBack = onBack) {
                if (s.useGps && points.any { it.accepted }) {
                    IconButton(onClick = {
                        scope.launch {
                            val hr = db.measurementDao().rangeReal(
                                com.pulseloop.ring.MeasurementKind.HEART_RATE.name, s.startedAt, s.endedAt ?: System.currentTimeMillis(),
                            ).map { it.timestamp to it.value }
                            com.pulseloop.service.GpxExport.share(context, s, points, ActivityMeta.label(s.type), hr)?.let { uri ->
                                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "application/gpx+xml"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(android.content.Intent.createChooser(intent, tr("Export route (GPX)")))
                            }
                        }
                    }) { Icon(Icons.Filled.Share, tr("Export route (GPX)"), tint = PulseColors.textSecondary) }
                }
                IconButton(onClick = { editing = true }) { Icon(Icons.Filled.Edit, tr("Edit workout"), tint = PulseColors.textSecondary) }
                IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, tr("Delete workout"), tint = PulseColors.danger) }
    }
    val corrections = rememberAccuracyCorrections()
    // The ring's accuracy corrections are the ring's: another device's readings are shown as it sent them.
    val figures = remember(s, hrSamples, profile, corrections, heartSource) {
        workoutFigures(s, durationSec, hrSamples, profile, if (heartSource != null) com.pulseloop.health.accuracy.Corrections.NONE else corrections)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            // Which workout, then the tabs. Left-aligned and quiet: the figures below are the point.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    // Decoration, not a tap target: no mint.
                    Modifier.size(48.dp).clip(CircleShape).dither(PulseColors.textSecondary, 0.18f),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(ActivityMeta.icon(s.type), null, tint = Look.text, modifier = Modifier.size(24.dp))
                }
                Column {
                    Text(ActivityMeta.label(s.type), style = androidx.compose.material3.MaterialTheme.typography.titleLarge.copy(fontSize = 24.sp, fontWeight = FontWeight.SemiBold), color = Look.text)
                    Text(dateRange(s, is24h), style = androidx.compose.material3.MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp), color = Look.textSecondary)
                }
            }
        }
        item { WorkoutTabs(tab) { tab = it } }
        if (tab == 0) {
            item { WorkoutSummaryTab(figures, s.steps, s.avgSpO2, figureSource) }
            if (s.useGps) {
                item { GpsBand(s, durationSec, units) }
                item { WorkoutMapView(points = points) }
                // Splits follow iOS's ActivityMetricSet — shown for pace/speed activities, not sport.
                if (ActivityMeta.metricSet(s.type).showsSplits) {
                    item { SplitsCard(points, units, s.type) }
                }
            }
        } else {
            item { WorkoutHeartTab(figures, profile?.age, heartSource) }
        }
        corrections.describe(setOf(
            com.pulseloop.health.accuracy.ComparisonMetric.HR_REST, com.pulseloop.health.accuracy.ComparisonMetric.HR_ACTIVE,
        ))?.let { item { AdjustedCaption(it) } }
        item { Spacer(Modifier.height(48.dp)) }
    }
    }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(tr("Delete workout?")) },
            text = { Text(tr("This removes the session and its recorded route. This can't be undone.")) },
            confirmButton = {
                PulseButton(PulseButtonStyle.Text, onClick = {
                    confirmDelete = false
                    scope.launch {
                        com.pulseloop.service.ActivityRollup.reverse(db, s)
                        db.activitySessionDao().upsert(s.copy(statusRaw = "deleted", updatedAt = System.currentTimeMillis()))
                        // Health Connect: remove this workout's exported records (best-effort,
                        // never fails the local delete — plan Phase 4 deletion hook, iOS parity).
                        com.pulseloop.health.HealthConnectWorkoutDeletion.removeSessionRecords(context, s.id)
                        onBack()
                    }
                }) { Text(tr("Delete"), color = PulseColors.danger) }
            },
            dismissButton = { PulseButton(PulseButtonStyle.Text, onClick = { confirmDelete = false }) { Text(tr("Cancel")) } },
        )
    }

    if (editing) {
        EditWorkoutSheet(
            session = s,
            saveError = editError,
            onDismiss = { editing = false; editError = null },
            onSave = { newType, newStart, newEnd ->
                editError = null
                scope.launch {
                    if (ActivityAggregates.applyEdit(db, s, newType, newStart, newEnd)) {
                        reload()
                        editing = false
                    } else {
                        editError = tr("Couldn't save these changes. Check the times and try again.")
                    }
                }
            },
        )
    }
}

/**
 * Limited post-finish editing: activity type and the start/end window. Everything derived —
 * distance, calories, HR/SpO2 aggregates, the daily rollup — is recomputed by
 * `ActivityAggregates.applyEdit` (ported from EditWorkoutSheet.swift / ActivityService.applyEdit,
 * iOS #57c).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditWorkoutSheet(
    session: ActivitySessionEntity,
    saveError: String?,
    onDismiss: () -> Unit,
    onSave: (type: String, startedAt: Long, endedAt: Long) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var type by remember { mutableStateOf(session.type) }
    var startedAt by remember { mutableLongStateOf(session.startedAt) }
    var endedAt by remember { mutableLongStateOf(session.endedAt ?: System.currentTimeMillis()) }
    var typeExpanded by remember { mutableStateOf(false) }

    val pauseMs = (session.totalPauseSeconds * 1000).toLong()
    val validationMessage = when {
        endedAt > System.currentTimeMillis() -> tr("End time can't be in the future.")
        endedAt - startedAt <= pauseMs ->
            if (session.totalPauseSeconds > 0)
                trf("The window must be longer than the {0} min of pauses in this workout.", maxOf(1, (session.totalPauseSeconds / 60).toInt()))
            else tr("End must be after the start.")
        else -> null
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = PulseColors.background) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(tr("Edit workout"), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = PulseColors.textPrimary)

            EditFieldRow(tr("Activity")) {
                Box {
                    PulseButton(PulseButtonStyle.Outlined, onClick = { typeExpanded = true }) {
                        Icon(ActivityMeta.icon(type), null, tint = PulseColors.accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(ActivityMeta.label(type))
                    }
                    DropdownMenu(expanded = typeExpanded, onDismissRequest = { typeExpanded = false }) {
                        ActivityMeta.ORDER.forEach { kind ->
                            DropdownMenuItem(
                                text = { Text(ActivityMeta.label(kind)) },
                                leadingIcon = { Icon(ActivityMeta.icon(kind), null) },
                                onClick = { type = kind; typeExpanded = false },
                            )
                        }
                    }
                }
            }

            EditFieldRow(tr("Starts")) {
                DateTimeButton(startedAt) { startedAt = it }
            }
            EditFieldRow(tr("Ends")) {
                DateTimeButton(endedAt) { endedAt = it }
            }

            val message = validationMessage ?: saveError
            Text(
                message
                    ?: tr("Distance, calories, and heart-rate stats are recalculated for the new window."),
                fontSize = 12.sp,
                color = if (message != null) PulseColors.warning else PulseColors.textMuted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            PulseButton(
                onClick = { onSave(type, startedAt, endedAt) },
                enabled = validationMessage == null,
                modifier = Modifier.fillMaxWidth(),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = PulseColors.accent),
            ) {
                Icon(Icons.Filled.Check, null)
                Spacer(Modifier.width(8.dp))
                Text(tr("Save changes"), fontWeight = FontWeight.SemiBold)
            }

            PulseButton(PulseButtonStyle.Text, onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(tr("Cancel"), color = PulseColors.textPrimary, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun EditFieldRow(title: String, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(PulseColors.cardSoft)
            .border(1.dp, PulseColors.borderSubtle, shape)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The title takes the weight and the control is capped, so neither a long translated
        // title nor a long activity/date label can squeeze the other to a sliver.
        Text(
            title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = PulseColors.textPrimary,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Box(Modifier.widthIn(max = 200.dp)) { content() }
    }
}

/** Tapping shows a date picker, then a time picker, combining into one epoch-millis value. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateTimeButton(valueMillis: Long, onChange: (Long) -> Unit) {
    var showDate by remember { mutableStateOf(false) }
    var showTime by remember { mutableStateOf(false) }
    var pendingDayMillis by remember { mutableLongStateOf(valueMillis) }

    PulseButton(PulseButtonStyle.Text, onClick = { showDate = true }) {
        Text(formatDateTime(valueMillis, android.text.format.DateFormat.is24HourFormat(LocalContext.current)), color = PulseColors.accent, fontWeight = FontWeight.Medium)
    }

    if (showDate) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = localMillisToUtcMidnight(valueMillis),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                    utcMidnightToLocalDayStart(utcTimeMillis) <= com.pulseloop.util.TimeUtil.startOfTodayLocal()
            },
        )
        DatePickerDialog(
            onDismissRequest = { showDate = false },
            confirmButton = {
                PulseButton(PulseButtonStyle.Text, onClick = {
                    val dayStart = state.selectedDateMillis?.let { utcMidnightToLocalDayStart(it) }
                    if (dayStart != null) {
                        val cal = Calendar.getInstance().apply { timeInMillis = valueMillis }
                        pendingDayMillis = Calendar.getInstance().apply {
                            timeInMillis = dayStart
                            set(Calendar.HOUR_OF_DAY, cal.get(Calendar.HOUR_OF_DAY))
                            set(Calendar.MINUTE, cal.get(Calendar.MINUTE))
                            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                        }.timeInMillis
                    }
                    showDate = false
                    showTime = true
                }) { Text(tr("Next")) }
            },
            dismissButton = { PulseButton(PulseButtonStyle.Text, onClick = { showDate = false }) { Text(tr("Cancel")) } },
        ) { DatePicker(state = state, title = null) }
    }

    if (showTime) {
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val cal = Calendar.getInstance().apply { timeInMillis = pendingDayMillis }
        val timeState = rememberTimePickerState(
            initialHour = cal.get(Calendar.HOUR_OF_DAY),
            initialMinute = cal.get(Calendar.MINUTE),
            // Honor the device's 12/24-hour preference like iOS's locale-aware picker.
            is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current),
        )
        AlertDialog(
            onDismissRequest = { showTime = false },
            title = { Text(tr("Time")) },
            // The dial doesn't fit a landscape dialog; the keyboard entry form does.
            text = { if (landscape) TimeInput(state = timeState) else TimePicker(state = timeState) },
            confirmButton = {
                PulseButton(PulseButtonStyle.Text, onClick = {
                    val result = Calendar.getInstance().apply {
                        timeInMillis = pendingDayMillis
                        set(Calendar.HOUR_OF_DAY, timeState.hour)
                        set(Calendar.MINUTE, timeState.minute)
                        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    onChange(result)
                    showTime = false
                }) { Text(tr("Done")) }
            },
            dismissButton = { PulseButton(PulseButtonStyle.Text, onClick = { showTime = false }) { Text(tr("Cancel")) } },
        )
    }
}

/** "Nov 4, 6:05 PM" / "4 de nov., 18:05": the locale's date order and the phone's clock. */
internal fun formatDateTime(millis: Long, is24h: Boolean): String =
    com.pulseloop.ui.components.PhoneFormat.date("MMMd", millis) + ", " +
        com.pulseloop.ui.components.PhoneFormat.clock(is24h, millis)

/** The calendar date of a local-epoch millis value, expressed at UTC midnight (what DatePicker wants). */
internal fun localMillisToUtcMidnight(localMillis: Long): Long {
    val date = java.time.Instant.ofEpochMilli(localMillis).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    return date.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
}

/** The local-midnight start-of-day for the calendar date a DatePicker reports as UTC-midnight millis. */
internal fun utcMidnightToLocalDayStart(utcMillis: Long): Long {
    val date = java.time.Instant.ofEpochMilli(utcMillis).atZone(java.time.ZoneOffset.UTC).toLocalDate()
    return date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
}

/** "Today · 6:05 – 6:43 PM" (WorkoutMetricsSections.dateRange). */
private fun dateRange(s: ActivitySessionEntity, is24h: Boolean): String {
    val cal = Calendar.getInstance()
    val startCal = Calendar.getInstance().apply { timeInMillis = s.startedAt }
    val sameDay = cal.get(Calendar.YEAR) == startCal.get(Calendar.YEAR) &&
        cal.get(Calendar.DAY_OF_YEAR) == startCal.get(Calendar.DAY_OF_YEAR)
    val yesterday = (Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }).let {
        it.get(Calendar.YEAR) == startCal.get(Calendar.YEAR) && it.get(Calendar.DAY_OF_YEAR) == startCal.get(Calendar.DAY_OF_YEAR)
    }
    val day = when {
        sameDay -> tr("Today")
        yesterday -> tr("Yesterday")
        else -> com.pulseloop.ui.components.PhoneFormat.date("MMMd", s.startedAt)
    }
    val ended = s.endedAt ?: return day
    val fmt = com.pulseloop.ui.components.PhoneFormat
    return "$day · ${fmt.clock(is24h, s.startedAt)} – ${fmt.clock(is24h, ended)}"
}

/** A GPS workout's distance and its pace (foot) or speed (cycling), following iOS's
 *  ActivityMetricSet. Duration and calories are already in the Summary card above. */
@Composable
private fun GpsBand(s: ActivitySessionEntity, durationSec: Int?, units: UnitSystem) {
    val metricSet = ActivityMeta.metricSet(s.type)
    val metrics = buildList {
        add(Pair(s.distanceMeters?.let { "%.2f".format(UnitConverter.distance(it, units)) } ?: "—", tr("Distance") + " · " + UnitConverter.distanceUnit(units)))
        when {
            metricSet.showsPace -> add(Pair(ActivityMeta.pace(s.distanceMeters, durationSec, units) ?: "—", tr("Pace") + " · " + ActivityMeta.paceUnit(units)))
            metricSet.showsSpeed -> ActivityMeta.speedParts(s.distanceMeters, durationSec, units)
                .let { add(Pair(it?.first ?: "—", tr("Speed") + (it?.second?.let { u -> " · " + u.lowercase() } ?: ""))) }
        }
    }
    Row(
        Modifier.fillMaxWidth().lookCard().padding(vertical = 16.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        metrics.forEachIndexed { i, (value, label) ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(value, style = androidx.compose.material3.MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp, fontWeight = FontWeight.SemiBold), color = Look.text, maxLines = 1)
                Text(label, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp), color = Look.textSecondary, maxLines = 2, textAlign = TextAlign.Center)
            }
            if (i != metrics.lastIndex) Box(Modifier.width(1.dp).height(40.dp).background(Look.border))
        }
    }
}

/** Both tabs' figures from the session and its heart-rate rows. Corrections are applied to the
 *  readings first (display only), so the average, zones, load and chart agree with each other. */
internal fun workoutFigures(
    s: ActivitySessionEntity,
    durationSec: Int?,
    raw: List<com.pulseloop.service.WorkoutHeart.Sample>,
    profile: com.pulseloop.data.entity.UserProfileEntity?,
    corrections: com.pulseloop.health.accuracy.Corrections,
): WorkoutFigures {
    val heartModel = com.pulseloop.service.WorkoutHeart
    val end = s.endedAt ?: System.currentTimeMillis()
    val samples = raw.map { it.copy(bpm = corrections.heartRate(it.bpm)) }
    val heart = heartModel.summary(samples, end, profile?.age)
    val load = heartModel.trainingLoad(samples, end, profile?.age, profile?.sex, profile?.hrRestingBaseline)
    val minutes = (durationSec ?: 0) / 60.0
    val resting = heartModel.restingCalories(minutes, profile?.sex, profile?.age, profile?.weightKg, profile?.heightCm)
    val total = s.calories
    // The recording device's own active figure when it gave one; else total minus the resting estimate.
    val active = s.activeCalories?.takeIf { total == null || it <= total }
        ?: if (total != null && resting != null && total > resting) total - resting else null
    // One point per 15 s: a 1 Hz stream would draw thousands of segments for nothing.
    val curve = samples.filter { it.bpm in heartModel.MIN_BPM..heartModel.MAX_BPM }
        .groupBy { (it.atMs - s.startedAt) / 15_000L }
        .toSortedMap()
        .map { (bucket, xs) -> bucket * 0.25 to xs.map { it.bpm }.average() }
    return WorkoutFigures(total, active, durationSec, heart, load, curve, ((end - s.startedAt) / 60_000.0))
}

/** Per-km (or per-mi) splits with relative pace bars; fastest split highlighted (SplitsTable). */
@Composable
private fun SplitsCard(points: List<ActivityGpsPointEntity>, units: UnitSystem, activityType: String) {
    val splitMeters = if (units == UnitSystem.IMPERIAL) 1609.344 else 1000.0
    val splitLabel = if (units == UnitSystem.IMPERIAL) "MI" else "KM"
    val paceUnit = ActivityMeta.paceUnit(units)
    val profile = remember(activityType) { ActivityTrackingProfile.profile(activityType) }
    val splits = remember(points, splitMeters, profile) { RouteDistanceEngine.splitSeconds(points, splitMeters, profile) }
    if (splits.isEmpty()) return

    val fastest = splits.min()
    val slowest = splits.max()
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(PulseColors.card)
            .border(1.dp, PulseColors.borderSubtle, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(tr("SPLITS"), style = com.pulseloop.ui.theme.PulseType.eyebrow, color = PulseColors.textSecondary)
        splits.forEachIndexed { index, seconds ->
            val isFastest = seconds == fastest
            val frac = if (slowest > fastest) (seconds - fastest) / (slowest - fastest) else 0.0
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "$splitLabel ${index + 1}",
                    fontSize = 12.sp, fontWeight = FontWeight.Medium, color = PulseColors.textSecondary,
                    modifier = Modifier.width(44.dp),
                )
                Box(Modifier.weight(1f).height(8.dp)) {
                    Box(Modifier.fillMaxSize().clip(CircleShape).background(PulseColors.cardSoft))
                    Box(
                        Modifier
                            // Faster = longer bar (invert the fraction).
                            .fillMaxWidth((0.25f + 0.75f * (1f - frac.toFloat())).coerceIn(0.05f, 1f))
                            .fillMaxHeight()
                            .clip(CircleShape)
                            // Fastest is "good", not "tap here": success, not mint.
                            .background(if (isFastest) PulseColors.success else PulseColors.distance),
                    )
                }
                Text(
                    paceLabel(seconds, paceUnit),
                    fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    color = if (isFastest) PulseColors.success else PulseColors.textPrimary,
                    modifier = Modifier.width(72.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                )
            }
        }
    }
}

/** Round to whole seconds *before* the min/sec split — 299.85 s must show 5:00 (iOS #43). */
private fun paceLabel(secPerUnit: Double, paceUnit: String): String {
    val total = Math.round(secPerUnit).toInt()
    return "%d:%02d %s".format(total / 60, total % 60, paceUnit)
}

/**
 * A stale route — the session id no longer resolves, e.g. after a delete or a demo-data reseed.
 * Fills the screen with a clear message and an explicit way back instead of a blank dead end
 * (iOS #101 `RecordViews.swift` `ContentUnavailableView`).
 */
@Composable
private fun MissingWorkout(onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(PulseColors.background).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.AutoMirrored.Filled.DirectionsRun, null, tint = PulseColors.textMuted, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(12.dp))
        Text(tr("Workout not found"), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = PulseColors.textPrimary)
        Spacer(Modifier.height(8.dp))
        Text(
            tr("This workout is no longer in local storage. It may have been deleted or replaced."),
            fontSize = 14.sp, color = PulseColors.textMuted, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        PulseButton(PulseButtonStyle.Text, onClick = onBack) { Text(tr("Back"), color = PulseColors.accent) }
    }
}
