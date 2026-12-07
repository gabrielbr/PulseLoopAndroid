package com.pulseloop.health.source

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.MenstruationPeriodRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.pulseloop.AppServices
import com.pulseloop.data.PulseLoopDatabase
import com.pulseloop.data.entity.ActivityDailyEntity
import com.pulseloop.data.entity.ActivitySessionEntity
import com.pulseloop.data.entity.PeriodEntity
import com.pulseloop.health.HealthConnectAvailability
import com.pulseloop.health.HealthConnectSdk
import com.pulseloop.ring.MeasurementKind
import com.pulseloop.ring.PulseEvent
import com.pulseloop.service.ActivityAggregates
import com.pulseloop.service.ActivityRollup
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * One import pass from the chosen source app ([HealthConnectSource]). Every reading becomes the
 * same [PulseEvent] a ring's history would produce and goes through the persistence subscriber,
 * so the import inherits everything that path already gets right: deterministic ids (a re-read
 * updates rather than duplicates), the user's deletions, sleep reconciliation by waking day, and
 * activity buckets summed per day.
 */
object HealthConnectSourceImporter {

    private const val TAG = "HCSource"
    private const val MAX_PAGES = 50
    private val passLock = Mutex()

    sealed interface Outcome {
        data object Off : Outcome
        data object Unavailable : Outcome
        data object NoPermission : Outcome
        data class Done(val stored: Int) : Outcome
        data class Failed(val message: String) : Outcome
    }

    suspend fun run(context: Context, now: Long = System.currentTimeMillis()): Outcome = passLock.withLock {
        if (!HealthConnectSource.isEnabled(context)) return Outcome.Off
        val pkg = HealthConnectSource.sourcePackage(context) ?: return Outcome.Off
        if (HealthConnectSdk.availability(context) != HealthConnectAvailability.AVAILABLE) return Outcome.Unavailable
        val client = HealthConnectClient.getOrCreate(context)
        val granted = runCatching { client.permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
        if (granted.none { it in HealthConnectSource.readPermissions }) return Outcome.NoPermission

        val services = AppServices.get(context)
        val db = services.db
        // The history permission lets Health Connect serve more than the 30 days before the first
        // grant; once it is held, one pass reaches back a year, then normal passes resume.
        val history = HealthConnectSource.HISTORY_PERMISSION in granted && !HealthConnectSource.historyImported(context)
        val window = if (history) (now - HealthConnectSource.HISTORY_DAYS * 86_400_000L)..now
            else HealthConnectSource.window(HealthConnectSource.lastImportAt(context), now)
        val range = TimeRangeFilter.between(Instant.ofEpochMilli(window.first), Instant.ofEpochMilli(window.last))
        val origin = setOf(DataOrigin(pkg))
        val events = mutableListOf<PulseEvent>()
        val failures = mutableListOf<String>()
        fun can(type: KClass<out Record>) = HealthPermission.getReadPermission(type) in granted
        suspend fun step(name: String, block: suspend () -> Unit) {
            runCatching { block() }.onFailure {
                Log.w(TAG, "import $name failed", it)
                failures += name
            }
        }

        step("heart rate") {
            if (can(HeartRateRecord::class)) readAll(client, HeartRateRecord::class, range, origin) { r ->
                r.samples.forEach { s ->
                    val bpm = s.beatsPerMinute.toDouble()
                    if (bpm in 30.0..230.0) events += PulseEvent.HistoryMeasurement(MeasurementKind.HEART_RATE, bpm, s.time)
                }
            }
        }
        step("HRV") {
            if (can(HeartRateVariabilityRmssdRecord::class)) readAll(client, HeartRateVariabilityRmssdRecord::class, range, origin) { r ->
                if (r.heartRateVariabilityMillis in 1.0..250.0) {
                    events += PulseEvent.HistoryMeasurement(MeasurementKind.HRV, r.heartRateVariabilityMillis, r.time)
                }
            }
        }
        step("blood oxygen") {
            if (can(OxygenSaturationRecord::class)) readAll(client, OxygenSaturationRecord::class, range, origin) { r ->
                val pct = r.percentage.value
                if (pct in 70.0..100.0) events += PulseEvent.HistoryMeasurement(MeasurementKind.SPO2, pct, r.time)
            }
        }
        step("respiratory rate") {
            if (can(RespiratoryRateRecord::class)) readAll(client, RespiratoryRateRecord::class, range, origin) { r ->
                if (r.rate in 4.0..60.0) events += PulseEvent.HistoryMeasurement(MeasurementKind.RESPIRATORY_RATE, r.rate, r.time)
            }
        }
        step("sleep") {
            if (can(SleepSessionRecord::class)) readAll(client, SleepSessionRecord::class, range, origin) { r ->
                val start = r.startTime.toEpochMilli() / 60_000L * 60_000L
                val minutes = HealthConnectSource.minuteStages(
                    start, r.endTime.toEpochMilli(),
                    r.stages.map { HealthConnectSource.Stage(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), it.stage) },
                )
                if (minutes != null) events += PulseEvent.SleepTimeline(Instant.ofEpochMilli(start), minutes, completeSession = true)
            }
        }
        step("steps") {
            if (can(StepsRecord::class)) {
                // Raw records, not Health Connect's aggregate: an aggregate leaves out any app that
                // isn't in the user's Activity priority list, even with this origin filter, and read
                // the source's steps as 0 (HealthConnectSpread).
                val stepSpans = mutableListOf<HealthConnectSpread.Span>()
                readAll(client, StepsRecord::class, range, origin) { r ->
                    stepSpans += HealthConnectSpread.Span(r.startTime.toEpochMilli(), r.endTime.toEpochMilli(), r.count.toDouble())
                }
                val distanceSpans = mutableListOf<HealthConnectSpread.Span>()
                if (can(DistanceRecord::class)) readAll(client, DistanceRecord::class, range, origin) { r ->
                    distanceSpans += HealthConnectSpread.Span(r.startTime.toEpochMilli(), r.endTime.toEpochMilli(), r.distance.inMeters)
                }
                val edges = HealthConnectSpread.grid(window.first, window.last, 900_000L)
                val steps = HealthConnectSpread.spread(stepSpans, edges)
                val meters = HealthConnectSpread.spread(distanceSpans, edges)
                for (i in steps.indices) {
                    val s = kotlin.math.round(steps[i]).toInt()
                    if (s > 0 || meters[i] > 0.5) {
                        events += PulseEvent.ActivityBucket(Instant.ofEpochMilli(edges[i]), s.coerceAtMost(50_000), meters[i])
                    }
                }
            }
        }

        // A history pass must not overwrite what the app already holds from before this source
        // (a ring's days): AGENTS.md "Connecting must never delete stored history". Days with
        // stored real steps or a night are left as they are; the rest of the year is filled in.
        if (history) {
            val zone = ZoneId.systemDefault()
            val recentFrom = now - HealthConnectSource.FIRST_IMPORT_DAYS * 86_400_000L
            val held = db.activityDailyDao().recentReal(limit = (HealthConnectSource.HISTORY_DAYS + 2).toInt())
                .filter { it.steps > 0 && it.date < recentFrom }.map { it.date }.toSet() +
                db.sleepSessionDao().inRangeReal(window.first, recentFrom).flatMap {
                    // A night belongs to both its evening and its morning: a source night stored
                    // under either would land on the ring's.
                    listOf(com.pulseloop.util.TimeUtil.startOfDayLocal(it.startAt), com.pulseloop.util.TimeUtil.startOfDayLocal(it.endAt))
                }
            fun dayOf(t: Instant) = t.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
            events.removeAll { e ->
                val at = when (e) {
                    is PulseEvent.ActivityBucket -> e.timestamp
                    is PulseEvent.HistoryMeasurement -> e.timestamp
                    is PulseEvent.SleepTimeline -> e.timestamp
                    else -> null
                } ?: return@removeAll false
                at.toEpochMilli() < recentFrom && dayOf(at) in held
            }
        }

        val stored = events.size
        services.persistence.ingest(events)

        // After the buckets, so the day rows exist and carry the device's own calorie figure.
        step("calories") {
            val totalOk = can(TotalCaloriesBurnedRecord::class)
            if (totalOk || can(ActiveCaloriesBurnedRecord::class)) {
                // Raw records spread over local days, for the same priority-list reason as steps.
                // Read from the start of the window's first day: a day's figure replaces the stored
                // one, so a day read from its middle would be cut to the part inside the window.
                val zone = ZoneId.systemDefault()
                val firstDay = Instant.ofEpochMilli(window.first).atZone(zone).toLocalDate()
                val lastDay = Instant.ofEpochMilli(window.last).atZone(zone).toLocalDate()
                val dayRange = TimeRangeFilter.between(firstDay.atStartOfDay(zone).toInstant(), Instant.ofEpochMilli(window.last))
                val spans = mutableListOf<HealthConnectSpread.Span>()
                if (totalOk) readAll(client, TotalCaloriesBurnedRecord::class, dayRange, origin) { r ->
                    spans += HealthConnectSpread.Span(r.startTime.toEpochMilli(), r.endTime.toEpochMilli(), r.energy.inKilocalories)
                } else readAll(client, ActiveCaloriesBurnedRecord::class, dayRange, origin) { r ->
                    spans += HealthConnectSpread.Span(r.startTime.toEpochMilli(), r.endTime.toEpochMilli(), r.energy.inKilocalories)
                }
                // Today ends at now, not midnight: some apps (Health Sync) write the whole day's
                // resting burn in the morning, which read as ~2,000 kcal at 7 am. Only the part of a
                // record that has already happened counts.
                val edges = generateSequence(firstDay) { it.plusDays(1) }.takeWhile { !it.isAfter(lastDay) }
                    .map { it.atStartOfDay(zone).toInstant().toEpochMilli() }.toList() + window.last
                val perDay = HealthConnectSpread.spread(spans, edges)
                val recentFrom = now - HealthConnectSource.FIRST_IMPORT_DAYS * 86_400_000L
                for (k in perDay.indices) {
                    val kcal = perDay[k]
                    if (kcal <= 0 || kcal > 20_000) continue
                    val day = edges[k]
                    val existing = db.activityDailyDao().byDay(day)
                    // A history pass leaves a day the app already held as it was.
                    if (history && day < recentFrom && existing != null && existing.source != HealthConnectSource.ACTIVITY_SOURCE &&
                        (existing.steps > 0 || existing.calories != null)) continue
                    db.activityDailyDao().upsert(
                        (existing ?: ActivityDailyEntity(date = day)).copy(
                            calories = kcal,
                            source = HealthConnectSource.ACTIVITY_SOURCE,
                            syncedAt = now,
                            updatedAt = now,
                        ),
                    )
                }
            }
            // A day the source sent no calories for gets the app's own estimate, as a ring's does.
            db.userProfileDao().get()?.let { p ->
                val profile = com.pulseloop.service.DailyCalorieEstimator.profileOf(p)
                for (d in 0 until 8) {
                    com.pulseloop.service.DailyCalorieEstimator.recompute(
                        com.pulseloop.util.TimeUtil.startOfDayLocal(now - d * 86_400_000L), db, profile,
                    )
                }
            }
        }
        var workouts = 0
        step("workouts") {
            if (can(ExerciseSessionRecord::class)) {
                val seen = HealthConnectSource.seenWorkouts(context)
                val fresh = mutableListOf<String>()
                readAll(client, ExerciseSessionRecord::class, range, origin) { r ->
                    val id = HealthConnectSource.WORKOUT_ID_PREFIX + r.metadata.id
                    if (id !in seen) fresh += id
                }
                if (fresh.isNotEmpty()) {
                    readAll(client, ExerciseSessionRecord::class, range, origin) { r ->
                        val id = HealthConnectSource.WORKOUT_ID_PREFIX + r.metadata.id
                        if (id in fresh && db.activitySessionDao().byId(id) == null && r.endTime > r.startTime) {
                            val session = ActivitySessionEntity(
                                id = id,
                                type = HealthConnectSource.workoutType(r.exerciseType),
                                statusRaw = "finished",
                                startedAt = r.startTime.toEpochMilli(),
                                endedAt = r.endTime.toEpochMilli(),
                                notes = r.title ?: "From ${HealthConnectSource.label(context, pkg)}",
                                useGps = false,
                            )
                            val summarized = ActivityAggregates.recompute(db, session)
                            db.activitySessionDao().upsert(summarized)
                            ActivityRollup.credit(db, summarized)
                            workouts++
                        }
                    }
                    HealthConnectSource.markWorkoutsSeen(context, fresh)
                }
            }
        }
        step("periods") {
            if (can(MenstruationPeriodRecord::class)) {
                val zone = ZoneId.systemDefault()
                val known = db.periodDao().all().map { it.startDay }.toSet()
                readAll(client, MenstruationPeriodRecord::class, range, origin) { r ->
                    val start = r.startTime.atZone(zone).toLocalDate().toEpochDay()
                    // The record's end is exclusive: a period ending at midnight ended the day before.
                    val end = r.endTime.minusMillis(1).atZone(zone).toLocalDate().toEpochDay().coerceAtLeast(start)
                    if (known.none { kotlin.math.abs(it - start) <= 2 }) {
                        db.periodDao().upsert(PeriodEntity(id = "hc-${r.metadata.id}", startDay = start, endDay = end))
                    }
                }
            }
        }

        val total = stored + workouts
        val error = failures.takeIf { it.isNotEmpty() }?.let { "Couldn't read ${it.joinToString(", ")}" }
        // The watermark only moves on a clean pass. It used to move whenever fewer than six types
        // failed, so a type that failed once (a background quota, a timeout) lost every day older
        // than the next pass's three-day overlap for good.
        HealthConnectSource.recordPass(context, now, total, error)
        if (history && error == null) HealthConnectSource.markHistoryImported(context)
        return if (error != null && failures.size >= 6) Outcome.Failed(error) else Outcome.Done(total)
    }

    private suspend fun <T : Record> readAll(
        client: HealthConnectClient,
        type: KClass<T>,
        range: TimeRangeFilter,
        origin: Set<DataOrigin>,
        consume: suspend (T) -> Unit,
    ) {
        var token: String? = null
        var pages = 0
        do {
            val response = client.readRecords(
                ReadRecordsRequest(type, range, dataOriginFilter = origin, pageSize = 1000, pageToken = token),
            )
            response.records.forEach { consume(it) }
            token = response.pageToken
            pages++
        } while (token != null && pages < MAX_PAGES)
    }
}

class HealthConnectSourceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!HealthConnectSource.isEnabled(applicationContext)) return Result.success()
        return runCatching { HealthConnectSourceImporter.run(applicationContext) }
            .fold({ Result.success() }, { Log.w("HCSource", "pass failed", it); Result.success() })
    }
}
