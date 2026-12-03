package com.pulseloop.ui.screens

import com.pulseloop.ui.i18n.trf
import com.pulseloop.ui.components.PulseButtonStyle
import com.pulseloop.ui.components.PulseButton

import com.pulseloop.ui.i18n.tr

import com.pulseloop.ui.components.switchRow

import com.pulseloop.ui.theme.dither
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Map
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.pulseloop.data.entity.ActivitySessionEntity
import com.pulseloop.settings.ApiKeyStore
import com.pulseloop.settings.UnitConverter
import com.pulseloop.settings.UnitSystem
import com.pulseloop.ui.components.ActivityMeta
import com.pulseloop.ui.components.ActivityRing
import com.pulseloop.ui.components.ActivityRings
import com.pulseloop.service.SleepFormat
import com.pulseloop.ui.theme.PulseColors
import com.pulseloop.ui.viewmodels.ActivityViewModel
import com.pulseloop.util.Formats
import kotlinx.coroutines.launch
import com.pulseloop.service.accept
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar

/** Monday..Sunday initials in the phone's language ("M T W…" / "S T Q…"), not always English. */
private fun weekLabels(): List<String> = java.time.DayOfWeek.values().map {
    it.getDisplayName(java.time.format.TextStyle.NARROW, java.util.Locale.getDefault())
}

/**
 * Activity dashboard — ported from ActivityView.swift: the daily summary card (colored stats +
 * concentric rings), "+ Record Activity" + history button, the TODAY workout list, and the
 * weekly-goal widget (progress ring + M–S day pills + tap-to-edit-goals).
 */
@Composable
fun ActivityScreen(
    navController: androidx.navigation.NavController? = null,
    viewModel: ActivityViewModel? = null,
    liveWorkout: com.pulseloop.service.LiveWorkoutManager? = null,
    // Heights of the glass top/bottom bars this screen scrolls under (0 when standalone).
    topBarPadding: androidx.compose.ui.unit.Dp = 0.dp,
    bottomBarPadding: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val state by (viewModel?.state?.collectAsState() ?: remember { mutableStateOf(ActivityViewModel.ActivityState()) })
    val context = LocalContext.current
    // remember{}: the ApiKeyStore constructor does Keystore + encrypted-prefs I/O — far
    // too expensive to repeat on every recomposition of this state-collecting screen.
    val units = remember { ApiKeyStore(context) }.resolvedUnitSystem
    val scope = rememberCoroutineScope()
    var pickerOpen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        com.pulseloop.ui.LaunchRequests.openWorkoutPicker.collect { open ->
            if (open) {
                pickerOpen = true
                com.pulseloop.ui.LaunchRequests.openWorkoutPicker.value = false
            }
        }
    }
    var historyOpen by remember { mutableStateOf(false) }
    var goalsOpen by remember { mutableStateOf(false) }

    // The workout foreground service is typed "health" (Android 14+), which requires holding
    // ACTIVITY_RECOGNITION or startForeground() throws — request it right before starting rather
    // than at app launch, since it's only needed for this one action.
    var pendingStart by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    // A denial used to do nothing at all; say why the workout didn't start.
    var permissionDenied by remember { mutableStateOf(false) }
    val activityRecognitionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val pending = pendingStart
        pendingStart = null
        if (!granted) permissionDenied = true
        if (granted && pending != null) {
            val (type, useGps) = pending
            scope.launch {
                liveWorkout?.start(type, useGps)
                navController?.navigate("record")
            }
        }
    }
    fun startWorkout(type: String, useGps: Boolean) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
            == PackageManager.PERMISSION_GRANTED
        ) {
            scope.launch {
                liveWorkout?.start(type, useGps)
                navController?.navigate("record")
            }
        } else {
            pendingStart = type to useGps
            activityRecognitionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
        }
    }

    // The workouts of the day on screen, not always today's: the day arrows move the whole tab,
    // and a list fixed to today hid every past workout behind the history button.
    val todayStart = com.pulseloop.util.TimeUtil.startOfTodayLocal()
    val dayStart = shownDayStart(state)
    val isToday = dayStart == todayStart
    val dayEnd = java.time.Instant.ofEpochMilli(dayStart).atZone(java.time.ZoneId.systemDefault())
        .toLocalDate().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    val todayWorkouts = remember(state.finishedWorkouts, dayStart, dayEnd) {
        state.finishedWorkouts.filter { it.startedAt in dayStart until dayEnd }
    }
    val todayIdx = ((Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1) + 6) % 7
    // recentDays is newest-first; index 0..6 = Monday..Sunday of this week's steps.
    val stepsByWeekday = weeklySteps(state, todayIdx)
    val days = weekLabels().mapIndexed { i, label ->
        WeeklyDay(label, completed = (stepsByWeekday[i] ?: 0) >= state.stepGoal, isToday = i == todayIdx)
    }

    val calm = com.pulseloop.ui.calm.NewLook.on
    // The new look (docs/new-look-plan.md, "Activity"): page colour, gutter, 720dp cap, Inter.
    com.pulseloop.ui.calm.CalmTypography(enabled = calm) {
    LazyColumn(
        modifier = if (calm) Modifier.fillMaxSize().background(com.pulseloop.ui.calm.CalmColors.page)
            .wrapContentWidth().widthIn(max = 720.dp).fillMaxWidth() else Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = if (calm) com.pulseloop.ui.calm.CalmShape.gutter else 16.dp,
            end = if (calm) com.pulseloop.ui.calm.CalmShape.gutter else 16.dp,
            top = 16.dp + topBarPadding, bottom = 16.dp + bottomBarPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Day navigation (issue #76): the summary + RECORDS cards follow the shown day, so a
        // past day's steps/distance/calories are reachable the way Sleep already allows.
        item { ActivityDayNavHeader(state, viewModel) }

        item { DailyActivitySummaryCard(state, units) }

        item {
            // Tonal, not filled mint: the Actions button is the screen's one filled accent, and
            // two filled CTAs side by side left no primary action to find.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                PulseButton(PulseButtonStyle.Tonal,
                    onClick = { pickerOpen = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("+ Record Activity"), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                FilledTonalIconButton(onClick = { historyOpen = true }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Filled.CalendarMonth, tr("Workout history"))
                }
                // Logging a forgotten workout used to be its own full-width card between the
                // summary and the day's workouts; it is the same job as recording one.
                FilledTonalIconButton(onClick = { navController?.navigate("log_past_activity") }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Filled.History, tr("Log Past Activity"))
                }
            }
        }

        item { DetectedActivityCard() }

        item {
            if (calm) Text(
                // A section heading in the new look, not a tracked-caps label.
                if (isToday) tr("Today") else dayHeaderLabel(dayStart),
                style = com.pulseloop.ui.calm.CalmType.sectionTitle, color = com.pulseloop.ui.calm.CalmColors.text,
                modifier = Modifier.padding(top = 8.dp),
            ) else Text(
                if (isToday) tr("TODAY") else dayHeaderLabel(dayStart).uppercase(),
                style = com.pulseloop.ui.theme.PulseType.eyebrow, color = PulseColors.textSecondary,
            )
        }
        if (todayWorkouts.isEmpty()) {
            item {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .activityCard()
                        .padding(vertical = 24.dp, horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    // Until the sessions have loaded the card keeps its size but says nothing, so
                    // "no workouts" never flashes for a day that has them.
                    val shown = Modifier.alpha(if (state.workoutsLoaded) 1f else 0f)
                    Text(
                        if (isToday) tr("No workouts recorded today") else trf("No workouts recorded on {0}", dayHeaderLabel(dayStart)),
                        fontSize = 14.sp, fontWeight = FontWeight.Medium, color = PulseColors.textPrimary, modifier = shown,
                    )
                    // On a past day the way in is Log Past Activity, not recording one now.
                    Text(
                        if (isToday) tr("Start one manually when your ring misses an activity.") else tr("Add one with Log Past Activity."),
                        fontSize = 12.sp, color = PulseColors.textMuted, modifier = shown,
                    )
                }
            }
        } else {
            items(todayWorkouts, key = { it.id }) { workout ->
                ActivityWorkoutRow(workout, units) {
                    navController?.navigate("activity_detail/${workout.id}")
                }
            }
        }

        // Moved from My Health: today's load belongs beside today's activity.
        if (state.dayOffset == 0) item { CardioLoadCard(state.workoutsLoaded to state.finishedWorkouts.size) }

        item { WeeklyGoalCard(state, days, onTap = { goalsOpen = true }) }
        // In-context door to My Health: after the week's goal, how the month went.
        if (navController != null) item {
            MyHealthEntryCard(tr("How the month went"), tr("Your activity trend and habits, in My Health")) {
                navController.navigate("my_health") { launchSingleTop = true }
            }
        }
        // The blocks behind today's total, each removable (issue #70). Under the summary rather
        // than beside it: it answers "why is that number wrong", which is a question you only ask
        // after reading the number.
        item {
            ActivityRecordsCard(
                viewModel = viewModel,
                units = units,
                dayStart = shownDayStart(state),
                dayLabel = shownDayLabel(state),
            )
        }
        item { Spacer(Modifier.height(64.dp)) }
    }
    }

    if (permissionDenied) {
        AlertDialog(
            onDismissRequest = { permissionDenied = false },
            title = { Text(tr("Permission needed")) },
            text = {
                Text(
                    tr("Recording a workout needs the Physical activity permission. " +
                        "You can allow it in Android Settings › Apps › PulseLoop › Permissions."),
                )
            },
            confirmButton = { PulseButton(PulseButtonStyle.Text, onClick = { permissionDenied = false }) { Text(tr("OK")) } },
        )
    }
    if (pickerOpen) {
        RecordTypePickerDialog(
            onDismiss = { pickerOpen = false },
            onStart = { type, useGps ->
                pickerOpen = false
                startWorkout(type, useGps)
            },
        )
    }
    if (historyOpen) {
        WorkoutHistoryDialog(
            sessions = state.finishedWorkouts,
            units = units,
            onDismiss = { historyOpen = false },
            onSelect = { id ->
                historyOpen = false
                navController?.navigate("activity_detail/$id")
            },
        )
    }
    if (goalsOpen && viewModel != null) {
        GoalEditorDialog(
            state = state,
            onDismiss = { goalsOpen = false },
            onSave = { steps, active, sleepMin, workouts ->
                goalsOpen = false
                scope.launch {
                    val saved = viewModel.saveGoals(steps, active, sleepMin, workouts)
                    com.pulseloop.service.GoalSync.afterManualSave(
                        context, saved, com.pulseloop.AppServices.get(context).coordinator,
                    )
                }
            },
        )
    }
}

/** recentDays keyed to this week's Monday..Sunday slots (nulls before tracking started). */
private fun weeklySteps(state: ActivityViewModel.ActivityState, todayIdx: Int): Map<Int, Int> {
    val dayMs = 86_400_000L
    val todayStart = com.pulseloop.util.TimeUtil.startOfTodayLocal()
    val byDate = state.recentDays.associate { it.date to it.steps }
    return (0..todayIdx).associateWith { i ->
        byDate[todayStart - (todayIdx - i) * dayMs] ?: 0
    }
}

// ─────────────────── Day navigation (issue #76) ───────────────────

/** Local-midnight key of the day the dashboard is showing. */
private fun shownDayStart(state: ActivityViewModel.ActivityState): Long =
    if (state.shownDay != 0L) state.shownDay else com.pulseloop.util.TimeUtil.startOfTodayLocal()

/** Label for the RECORDS card's empty text: "today" as before, else the shown date. */
private fun shownDayLabel(state: ActivityViewModel.ActivityState): String {
    val today = com.pulseloop.util.TimeUtil.startOfTodayLocal()
    return if (shownDayStart(state) == today) "today"
    else dayHeaderLabel(shownDayStart(state)).lowercase()
}

/** ‹ older · date · newer › stepper above the dashboard — the Sleep header's shape (iOS #84),
 *  minus the swipe/picker: Activity needs only to reach days the store already holds. */
@Composable
private fun ActivityDayNavHeader(state: ActivityViewModel.ActivityState, viewModel: ActivityViewModel?) {
    val canOlder = state.dayOffset < state.maxDayOffset
    val canNewer = state.dayOffset > 0
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        ActivityNavChevron(Icons.Filled.ChevronLeft, tr("Previous day"), canOlder) { viewModel?.stepDay(older = true) }
        Text(
            dayHeaderLabel(shownDayStart(state)),
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = PulseColors.textPrimary,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        ActivityNavChevron(Icons.Filled.ChevronRight, tr("Next day"), canNewer) { viewModel?.stepDay(older = false) }
    }
}

@Composable
private fun ActivityNavChevron(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, contentDescription = label,
            tint = if (enabled) PulseColors.textPrimary else PulseColors.textMuted.copy(alpha = 0.4f),
        )
    }
}

/** Same phrasing as Sleep's header: Today / Yesterday / weekday / date. */
private fun dayHeaderLabel(dayMillis: Long): String {
    val today = com.pulseloop.util.TimeUtil.startOfTodayLocal()
    val daysAgo = ((today - dayMillis) / 86_400_000L).toInt()
    val date = Instant.ofEpochMilli(dayMillis).atZone(ZoneId.systemDefault())
    return when {
        daysAgo <= 0 -> tr("Today")
        daysAgo == 1 -> tr("Yesterday")
        daysAgo < 7 -> com.pulseloop.ui.components.PhoneFormat.date("EEEE", date)
        date.year == java.time.Year.now().value -> com.pulseloop.ui.components.PhoneFormat.date("EEEMMMd", date)
        else -> com.pulseloop.ui.components.PhoneFormat.date("yMMMd", date)
    }
}

// ─────────────────── Daily summary card (stats + rings) ───────────────────

@Composable
private fun DailyActivitySummaryCard(state: ActivityViewModel.ActivityState, units: UnitSystem) {
    // The shown day's totals, not always-today: day navigation must move this card (issue #76).
    // No fallback to today: a day with no stored row is a day with no data, not today's (issue #101).
    // WeeklyGoalCard keeps reading state.today — a week widget is about the live week.
    val today = state.daySummary
    val distValue = today?.distanceMeters?.let { Formats.distance(UnitConverter.distance(it, units)) }
    Row(
        Modifier
            .fillMaxWidth()
            .activityCard()
            .padding(if (com.pulseloop.ui.calm.NewLook.on) 20.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row {
                SummaryMetric(tr("Steps"), today?.steps?.let { Formats.count(it) } ?: "—", null, PulseColors.steps, Modifier.weight(1f))
                SummaryMetric(tr("Distance"), distValue ?: "—", if (distValue != null) UnitConverter.distanceUnit(units) else null, PulseColors.distance, Modifier.weight(1f))
            }
            // The same figure the Today screen shows, not the row's raw `calories` (issue #101).
            val calories = state.dayCalories
            SummaryMetric(tr("Calories"), calories?.let { Formats.count(it.toInt()) } ?: "—", if (calories != null) tr("kcal") else null, PulseColors.calories)
        }
        ActivityRings(
            rings = listOf(
                ActivityRing(today?.steps?.toDouble(), state.stepGoal.toDouble(), PulseColors.steps),
                ActivityRing(today?.distanceMeters, state.distanceGoalMeters, PulseColors.distance),
                ActivityRing(state.dayActiveCalories, state.caloriesGoal.toDouble(), PulseColors.calories),
            ),
            size = 112.dp,
            strokeWidth = 11.dp,
            ringSpacing = 5.dp,
            labels = listOf(tr("steps"), tr("distance"), tr("calories")),
        )
    }
}

@Composable
private fun SummaryMetric(label: String, value: String, unit: String?, color: Color, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val calm = com.pulseloop.ui.calm.NewLook.on
        if (calm) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // The metric's colour stays on its dot; the name reads as text, not a coloured caps label.
            Box(Modifier.size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(color))
            Text(label, style = com.pulseloop.ui.calm.CalmType.bodySmall, color = com.pulseloop.ui.calm.CalmColors.textSecondary, maxLines = 1)
        } else Text(
            label.uppercase(),
            style = com.pulseloop.ui.theme.PulseType.eyebrow, color = color, maxLines = 1,
        )
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // weight(fill = false): bounded so the unit beside it is never squeezed off.
            if (calm) Text(
                value, style = com.pulseloop.ui.calm.CalmType.display, color = com.pulseloop.ui.calm.CalmColors.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            ) else Text(
                value, fontSize = 32.sp, fontWeight = FontWeight.SemiBold,
                color = PulseColors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (unit != null) {
                Text(unit, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = PulseColors.textMuted, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
    }
}

// ─────────────────── Workout row ───────────────────

/** One workout in the TODAY list / history sheet (ActivityWorkoutRow in Swift). */
@Composable
fun ActivityWorkoutRow(session: ActivitySessionEntity, units: UnitSystem, onTap: () -> Unit) {
    val corrections = rememberAccuracyCorrections()
    val calm = com.pulseloop.ui.calm.NewLook.on
    val durationSec = session.endedAt?.let { ((it - session.startedAt) / 1000 - session.totalPauseSeconds).toInt() }
    Row(
        Modifier
            .fillMaxWidth()
            .activityCard()
            .clickable(role = Role.Button, onClick = onTap)
            .padding(if (calm) 16.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                // A plain raised tile in the new look; the dither is the old look's.
                .then(if (calm) Modifier.background(com.pulseloop.ui.calm.CalmColors.cardRaised) else Modifier.dither(PulseColors.accent, 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(ActivityMeta.icon(session.type), null, tint = PulseColors.accent, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The label takes the weight (not a Spacer) so a long translated type name
                // ellipsizes instead of squeezing the start time.
                Text(
                    ActivityMeta.label(session.type),
                    fontSize = if (calm) 16.sp else 14.sp, fontWeight = FontWeight.SemiBold,
                    color = if (calm) com.pulseloop.ui.calm.CalmColors.text else PulseColors.textPrimary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(com.pulseloop.ui.components.PhoneFormat.clock(LocalContext.current, session.startedAt), fontSize = 12.sp, color = PulseColors.textMuted)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (durationSec != null) {
                    Text(durationLabel(durationSec), fontSize = 12.sp, color = PulseColors.textSecondary)
                }
                session.distanceMeters?.takeIf { it > 0 }?.let {
                    Text(
                        "%.2f %s".format(UnitConverter.distance(it, units), UnitConverter.distanceUnit(units)),
                        fontSize = 12.sp, color = PulseColors.textSecondary,
                    )
                }
                session.avgHeartRate?.let {
                    Text(trf("{0} bpm avg", corrections.heartRate(it).toInt()), fontSize = 12.sp, color = PulseColors.textSecondary)
                }
                Spacer(Modifier.weight(1f))
                if (session.useGps && session.gpsPointCount > 1) {
                    Icon(Icons.Filled.Map, null, tint = PulseColors.textMuted, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

/** The card surface, in whichever look is on, so every Activity card matches. */
@Composable
private fun Modifier.activityCard(): Modifier {
    val calm = com.pulseloop.ui.calm.NewLook.on
    val shape = RoundedCornerShape(if (calm) com.pulseloop.ui.calm.CalmShape.radius else 8.dp)
    return this.clip(shape)
        .background(if (calm) com.pulseloop.ui.calm.CalmColors.card else PulseColors.card)
        .border(1.dp, if (calm) com.pulseloop.ui.calm.CalmColors.border else PulseColors.borderSubtle, shape)
}

private fun durationLabel(seconds: Int): String = Formats.durationCompact(seconds / 60)

// ─────────────────── Weekly goal widget ───────────────────

data class WeeklyDay(val label: String, val completed: Boolean, val isToday: Boolean)

@Composable
private fun WeeklyGoalCard(state: ActivityViewModel.ActivityState, days: List<WeeklyDay>, onTap: () -> Unit) {
    val calm = com.pulseloop.ui.calm.NewLook.on
    val activeMinutes = state.today?.activeMinutes ?: 0
    val activeDayCount = days.count { it.completed }
    Column(
        Modifier
            .fillMaxWidth()
            .activityCard()
            .clickable(role = Role.Button, onClick = onTap)
            .padding(if (calm) 20.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ProgressRing(
                value = activeMinutes.toDouble(),
                max = state.activeMinutesGoal.toDouble(),
                color = PulseColors.steps,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("$activeMinutes", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = PulseColors.textPrimary)
                    if (calm) Text(tr("min"), style = com.pulseloop.ui.calm.CalmType.label, color = com.pulseloop.ui.calm.CalmColors.textSecondary)
                    else Text(tr("MIN"), style = com.pulseloop.ui.theme.PulseType.eyebrow, color = PulseColors.textSecondary)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (calm) {
                    // The heading is the card's name; the count follows it (no kicker over a heading).
                    Text(tr("Weekly goal"), style = com.pulseloop.ui.calm.CalmType.title, color = com.pulseloop.ui.calm.CalmColors.text)
                    Text(trf("{0} of 7 active days", activeDayCount), style = com.pulseloop.ui.calm.CalmType.bodySmall, color = com.pulseloop.ui.calm.CalmColors.textSecondary)
                } else {
                    Text(
                        tr("WEEKLY GOAL"),
                        style = com.pulseloop.ui.theme.PulseType.eyebrow, color = PulseColors.textSecondary,
                    )
                    Text(trf("{0} of 7 active days", activeDayCount), fontSize = 16.sp, color = PulseColors.textPrimary)
                }
            }
        }
        WeeklyPillCalendar(days)
    }
}

@Composable
private fun ProgressRing(
    value: Double,
    max: Double,
    color: Color,
    size: androidx.compose.ui.unit.Dp = 84.dp,
    stroke: androidx.compose.ui.unit.Dp = 9.dp,
    center: @Composable () -> Unit,
) {
    val progress = com.pulseloop.ui.theme.sweepIn(if (max <= 0) 0f else (value / max).coerceIn(0.0, 1.0).toFloat())
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(size)) {
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            val strokePx = stroke.toPx()
            val inset = strokePx / 2
            drawArc(
                color = PulseColors.elevated,
                startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                size = androidx.compose.ui.geometry.Size(this.size.width - strokePx, this.size.height - strokePx),
                style = androidx.compose.ui.graphics.drawscope.Stroke(strokePx),
            )
            drawArc(
                color = color,
                startAngle = -90f, sweepAngle = 360f * progress, useCenter = false,
                topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                size = androidx.compose.ui.geometry.Size(this.size.width - strokePx, this.size.height - strokePx),
                style = androidx.compose.ui.graphics.drawscope.Stroke(strokePx, cap = androidx.compose.ui.graphics.StrokeCap.Round),
            )
        }
        center()
    }
}

@Composable
private fun WeeklyPillCalendar(days: List<WeeklyDay>) {
    Row(Modifier.fillMaxWidth()) {
        days.forEach { day ->
            Column(
                Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(width = 24.dp, height = 40.dp)
                        .clip(CircleShape)
                        .then(if (day.completed) Modifier.dither(PulseColors.steps, 0.22f) else Modifier.background(PulseColors.cardSoft))
                        .border(
                            1.dp,
                            when {
                                day.completed -> PulseColors.steps.copy(alpha = 0.5f)
                                // Today is a state, not a tap target: no mint.
                                day.isToday -> PulseColors.textSecondary
                                else -> PulseColors.borderSubtle
                            },
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (day.completed) "✓" else if (day.isToday) "•" else "",
                        fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        color = if (day.completed) PulseColors.steps else PulseColors.textPrimary,
                    )
                }
                Text(
                    day.label,
                    style = com.pulseloop.ui.theme.PulseType.eyebrow, 
                    color = if (day.isToday) PulseColors.textPrimary else PulseColors.textMuted,
                )
            }
        }
    }
}

// ─────────────────── Dialogs ───────────────────

/** Workout-type picker (RecordSelectView, condensed to a dialog). GPS toggle for outdoor types. */
@Composable
private fun RecordTypePickerDialog(onDismiss: () -> Unit, onStart: (String, Boolean) -> Unit) {
    var selected by remember { mutableStateOf("run") }
    var useGps by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Record activity")) },
        text = {
            // Scrolls: eight types plus the GPS row overflow a landscape or large-font dialog.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ActivityMeta.ORDER.forEach { type ->
                        val active = type == selected
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .then(if (active) Modifier.dither(PulseColors.accent, 0.18f) else Modifier.background(Color.Transparent))
                                .selectable(selected = active, role = Role.RadioButton) { selected = type }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(ActivityMeta.icon(type), null, tint = PulseColors.accent, modifier = Modifier.size(20.dp))
                            Column {
                                Text(ActivityMeta.label(type), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text(ActivityMeta.helper(type), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (ActivityMeta.gpsCapable(selected)) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp)
                        .switchRow(checked = useGps, onCheckedChange = { useGps = it }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(tr("Track GPS route"), fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Switch(checked = useGps, onCheckedChange = null)
                    }
                }
            }
        },
        confirmButton = {
            PulseButton(PulseButtonStyle.Text, onClick = { onStart(selected, useGps && ActivityMeta.gpsCapable(selected)) }) { Text(tr("Start")) }
        },
        dismissButton = { PulseButton(PulseButtonStyle.Text, onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/** All finished workouts (WorkoutHistorySheet), grouped by day with TODAY/YESTERDAY/date headers
 *  (iOS #61 ActivityView day grouping). Sessions arrive newest-first (recentFlow `startedAt DESC`),
 *  so `groupBy` keeps each day's rows newest-first and the day keys sort descending. */
@Composable
private fun WorkoutHistoryDialog(
    sessions: List<ActivitySessionEntity>,
    units: UnitSystem,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val zone = remember { ZoneId.systemDefault() }
    val today = remember { LocalDate.now(zone) }
    val groups = remember(sessions) {
        sessions.groupBy { Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalDate() }
            .toList().sortedByDescending { it.first }
    }
    fun header(day: LocalDate): String = when (day) {
        today -> tr("TODAY")
        today.minusDays(1) -> tr("YESTERDAY")
        // Locale.ROOT: iOS's uppercased() is locale-insensitive; a Turkish locale would turn
        // month-name i's into dotted İ otherwise.
        else -> com.pulseloop.ui.components.PhoneFormat.date("EEEEMMMMd", day).uppercase(java.util.Locale.ROOT)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Workout history")) },
        text = {
            if (groups.isEmpty()) {
                Text(tr("No workouts yet — recorded workouts will appear here."))
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.heightIn(max = 420.dp)) {
                    groups.forEachIndexed { index, (day, daySessions) ->
                        item(key = "header-$day") {
                            Text(
                                header(day),
                                style = com.pulseloop.ui.theme.PulseType.eyebrow,
                                color = PulseColors.textSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = if (index == 0) 0.dp else 8.dp),
                            )
                        }
                        items(daySessions.size, key = { daySessions[it].id }) { i ->
                            ActivityWorkoutRow(daySessions[i], units) { onSelect(daySessions[i].id) }
                        }
                    }
                }
            }
        },
        confirmButton = { PulseButton(PulseButtonStyle.Text, onClick = onDismiss) { Text(tr("Done")) } },
    )
}

/** Goal steppers for the fields the Android goal entity has (GoalEditorSheet, adapted). */
@Composable
private fun GoalEditorDialog(
    state: ActivityViewModel.ActivityState,
    onDismiss: () -> Unit,
    onSave: (Int, Int, Int, Int) -> Unit,
) {
    var steps by remember { mutableStateOf(state.stepGoal.toFloat()) }
    var active by remember { mutableStateOf(state.activeMinutesGoal.toFloat()) }
    var sleepH by remember { mutableStateOf(state.sleepMinutesGoal / 60f) }
    var workouts by remember { mutableStateOf(state.workoutsPerWeekGoal.toFloat()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Edit goals")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GoalSlider(tr("Steps"), Formats.count((steps / 500).toInt() * 500), steps, 2000f..20000f) { steps = it }
                GoalSlider(tr("Active minutes"), com.pulseloop.ui.i18n.trf("{0} min", active.toInt()), active, 10f..180f) { active = it }
                GoalSlider(tr("Sleep"), "%.1f h".format((sleepH * 2).toInt() / 2f), sleepH, 5f..10f) { sleepH = it }
                GoalSlider(tr("Workouts / week"), "${workouts.toInt()}", workouts, 1f..7f) { workouts = it }
            }
        },
        confirmButton = {
            PulseButton(PulseButtonStyle.Text, onClick = {
                onSave((steps / 500).toInt() * 500, active.toInt(), ((sleepH * 2).toInt() * 30), workouts.toInt())
            }) { Text(tr("Save")) }
        },
        dismissButton = { PulseButton(PulseButtonStyle.Text, onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun GoalSlider(label: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Column {
        Row {
            Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(valueText, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

/**
 * The individual activity records behind a day's total, each deletable (issue #70).
 *
 * The counterpart to the vitals READINGS list from #60, and asked for by the same reporter for the
 * same reason: a ring logs activity in intraday blocks, so a day's steps are a couple of dozen rows
 * rather than one figure, and a single block inflated by carrying the ring rather than wearing it
 * is otherwise stuck in the total for good. Deletion only, like #60 — a recorded value can be
 * removed, never edited into a different one.
 *
 * Collapsed by default and paged, because a day is a couple of dozen rows and a week is not.
 */
@Composable
private fun ActivityRecordsCard(
    viewModel: ActivityViewModel?,
    units: UnitSystem,
    dayStart: Long,
    dayLabel: String,
) {
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var buckets by remember(dayStart) { mutableStateOf<List<com.pulseloop.data.entity.ActivityBucketEntity>?>(null) }
    var pending by remember { mutableStateOf<com.pulseloop.data.entity.ActivityBucketEntity?>(null) }
    var visibleCount by remember(dayStart) { mutableStateOf(ACTIVITY_RECORDS_PAGE_SIZE) }
    val shape = RoundedCornerShape(8.dp)

    // Loaded only when opened: the list is a query per day and most visits never expand it.
    LaunchedEffect(expanded, dayStart) {
        if (expanded && buckets == null) buckets = viewModel?.bucketsForDay(dayStart) ?: emptyList()
    }

    val context = LocalContext.current
    fun timeOf(startEpoch: Long): String = com.pulseloop.ui.components.PhoneFormat.clock(context, startEpoch)

    Column(
        Modifier.fillMaxWidth().clip(shape).background(PulseColors.card).border(1.dp, PulseColors.borderSubtle, shape),
    ) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (expanded) tr("Hide activity records") else tr("Show activity records"),
                ) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) tr("Expanded") else tr("Collapsed") }
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("RECORDS"),
                style = com.pulseloop.ui.theme.PulseType.eyebrow, fontWeight = FontWeight.SemiBold,
                color = PulseColors.textSecondary,
            )
            Spacer(Modifier.weight(1f))
            buckets?.let {
                Text(it.size.toString(), fontSize = 12.sp, color = PulseColors.textMuted, modifier = Modifier.padding(end = 8.dp))
            }
            Icon(
                if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = PulseColors.textMuted,
                modifier = Modifier.size(20.dp),
            )
        }

        if (expanded) {
            val rows = buckets
            when {
                rows == null -> Text(
                    tr("Loading…"),
                    fontSize = 14.sp, color = PulseColors.textMuted,
                    modifier = Modifier.padding(start = 16.dp, bottom = 12.dp),
                )
                rows.isEmpty() -> Text(
                    trf("No activity records synced for {0} yet.", dayLabel),
                    fontSize = 14.sp, color = PulseColors.textMuted,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                )
                else -> {
                    // Not a nested LazyColumn — this card already sits inside one.
                    rows.take(visibleCount).forEach { bucket ->
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                timeOf(bucket.startEpoch),
                                fontSize = 14.sp, color = PulseColors.textSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                trf("{0} steps", Formats.count(bucket.steps)),
                                fontSize = 14.sp, fontWeight = FontWeight.Medium, color = PulseColors.textPrimary,
                            )
                            if (bucket.distanceMeters > 0) {
                                Text(
                                    " · " + "%.2f %s".format(UnitConverter.distance(bucket.distanceMeters, units), UnitConverter.distanceUnit(units)),
                                    fontSize = 12.sp, color = PulseColors.textMuted,
                                )
                            }
                            IconButton(onClick = { pending = bucket }) {
                                Icon(
                                    Icons.Filled.DeleteOutline,
                                    contentDescription = tr("Delete this activity record"),
                                    tint = PulseColors.textMuted,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                    if (rows.size > visibleCount) {
                        PulseButton(PulseButtonStyle.Text,
                            onClick = { visibleCount += ACTIVITY_RECORDS_PAGE_SIZE },
                            modifier = Modifier.padding(start = 8.dp),
                        ) {
                            Text(trf("Show {0} more", minOf(ACTIVITY_RECORDS_PAGE_SIZE, rows.size - visibleCount)), fontSize = 14.sp)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }

    pending?.let { bucket ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(tr("Delete this activity record?")) },
            text = {
                Text(
                    trf("{0} steps at {1}.", Formats.count(bucket.steps), timeOf(bucket.startEpoch)) +
                        tr("\n\nThe day's total drops by that much. This can't be undone, and the record " +
                        "stays deleted the next time this day syncs."),
                )
            },
            confirmButton = {
                PulseButton(PulseButtonStyle.Text, onClick = {
                    val target = bucket
                    pending = null
                    scope.launch { buckets = viewModel?.deleteBucket(target.startEpoch) ?: buckets }
                }) { Text(tr("Delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { PulseButton(PulseButtonStyle.Text, onClick = { pending = null }) { Text(tr("Cancel")) } },
        )
    }
}

/** How many activity records the list shows before asking (issue #70). */
private const val ACTIVITY_RECORDS_PAGE_SIZE = 50


/**
 * One quiet row, once: let PulseLoop read workouts another device saved to Health Connect, so they
 * are offered here (OtherDeviceWorkouts). Hidden when granted, dismissed, or not applicable.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OtherDeviceWorkoutsPrompt(onGranted: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("activity_detection", android.content.Context.MODE_PRIVATE) }
    var dismissed by remember { mutableStateOf(prefs.getBoolean("otherDevicesDismissed", false)) }
    var tick by remember { mutableIntStateOf(0) }
    val show by produceState(false, tick, dismissed) {
        value = !dismissed && com.pulseloop.service.OtherDeviceWorkouts.applies(context) &&
            // Asks again when only the workouts were allowed: a workout another device recorded
            // is scored on that device's heart rate, which needs its own read.
            !com.pulseloop.service.OtherDeviceWorkouts.fullyGranted(context)
    }
    val launcher = rememberLauncherForActivityResult(
        androidx.health.connect.client.PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        tick++
        if (com.pulseloop.service.OtherDeviceWorkouts.READ in granted) onGranted()
    }
    if (!show) return
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(PulseColors.card)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(8.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(tr("Workouts from your other devices"), style = com.pulseloop.ui.theme.PulseType.title, color = PulseColors.textPrimary)
        Text(
            tr("If a watch or another app records your workouts in Health Connect, PulseLoop can offer them here to add with a tap, with that device's heart rate, calories and steps."),
            style = com.pulseloop.ui.theme.PulseType.body,
            color = PulseColors.textSecondary,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PulseButton(PulseButtonStyle.Tonal, onClick = { launcher.launch(com.pulseloop.service.OtherDeviceWorkouts.REQUEST) }) {
                Text(tr("Allow"))
            }
            PulseButton(PulseButtonStyle.Text, onClick = {
                dismissed = true
                prefs.edit().putBoolean("otherDevicesDismissed", true).apply()
            }) { Text(tr("Not now")) }
        }
    }
}

/**
 * Workouts and naps the ring's data suggests, waiting for the user's answer. Nothing is recorded
 * until they confirm; a discard is remembered so the same stretch isn't offered again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetectedActivityCard() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val db = remember { com.pulseloop.data.PulseLoopDatabase.getInstance(context) }
    val scope = rememberCoroutineScope()
    val snackbar = com.pulseloop.ui.components.LocalAppSnackbar.current
    var tick by remember { mutableIntStateOf(0) }
    val proposals by produceState<List<com.pulseloop.service.ActivityDetection.Proposal>>(emptyList(), tick) {
        value = runCatching { com.pulseloop.service.ActivityDetection.load(context, db) }.getOrDefault(emptyList())
    }
    OtherDeviceWorkoutsPrompt(onGranted = { tick++ })
    if (proposals.isEmpty()) return
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(PulseColors.card)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(8.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(tr("DETECTED · REVIEW"), style = com.pulseloop.ui.theme.PulseType.eyebrow, color = PulseColors.textSecondary)
        proposals.forEach { p ->
            // The classifier's best guess is selected; the rest follow in order of likelihood.
            var type by remember(p.key) { mutableStateOf(p.bestType) }
            val isNap = p.kind == com.pulseloop.service.ActivityDetection.Proposal.Kind.NAP
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    (if (isNap) tr("Possible nap") else com.pulseloop.notifications.ActivityDetectionNotifier.phrase(type)) + " · " + trf("{0} min", p.minutes),
                    fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = PulseColors.textPrimary,
                )
                Text(
                    "${com.pulseloop.ui.components.PhoneFormat.date("EEE", p.startAt)} ${com.pulseloop.ui.components.PhoneFormat.clock(context, p.startAt)} · ${p.detail}",
                    fontSize = 12.sp, color = PulseColors.textMuted,
                )
                if (!isNap) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        p.guesses.ifEmpty { listOf(p.bestType) }.take(6).forEach { t ->
                            androidx.compose.material3.FilterChip(
                                selected = t == type,
                                onClick = { type = t },
                                label = { Text(ActivityMeta.label(t), fontSize = 14.sp) },
                            )
                        }
                    }
                }
                // FlowRow: the two translated actions wrap rather than overflow the card.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PulseButton(PulseButtonStyle.Tonal, onClick = {
                        scope.launch {
                            // The card leaves as soon as this lands, so the snackbar is the only
                            // sign it worked; a failure keeps the card and says so.
                            val saved = runCatching { com.pulseloop.service.ActivityDetection.accept(context, db, p, type) }
                            snackbar?.show(
                                when {
                                    saved.isFailure && isNap -> tr("Couldn't add the nap. Try again.")
                                    saved.isFailure -> tr("Couldn't add the workout. Try again.")
                                    isNap -> tr("Nap added")
                                    else -> trf("Workout added: {0}", ActivityMeta.label(type))
                                },
                            )
                            tick++
                        }
                    }) { Text(if (isNap) tr("Yes, a nap") else tr("Add workout"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
                    PulseButton(PulseButtonStyle.Text, onClick = { com.pulseloop.service.ActivityDetection.answer(context, p); tick++ }) {
                        Text(tr("Not this"), fontSize = 14.sp, color = PulseColors.textSecondary)
                    }
                }
            }
        }
    }
}
