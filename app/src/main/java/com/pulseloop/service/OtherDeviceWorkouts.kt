package com.pulseloop.service

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.pulseloop.health.HealthConnectAvailability
import com.pulseloop.health.HealthConnectSdk
import com.pulseloop.health.source.HealthConnectSource
import com.pulseloop.ui.i18n.trf
import java.time.Instant

/**
 * Workouts another device or app saved to Health Connect (a watch, Strava, Samsung Health), offered
 * on the Activity tab as suggestions, with a ring paired too. The other device knew a workout was
 * happening, so its type and times beat any guess from the ring's 5-minute heart-rate grid.
 *
 * Rules, each of which fails silently if broken:
 * - **PulseLoop's own records are never read back.** Its exported workouts come back from Health
 *   Connect under its own package, which is filtered out here.
 * - **Nothing is saved without a tap**, like every detection (AGENTS.md "Detected workouts").
 * - **An accepted one keeps the `hc-` id** ([HealthConnectSource.WORKOUT_ID_PREFIX]), so the
 *   export skips it (`WorkoutExporter`) and it is never written back under PulseLoop's name.
 * - **Off while Health Connect is the data source**: that mode already imports these workouts.
 */
object OtherDeviceWorkouts {

    data class Found(
        /** `hc-` + the Health Connect record id: the session id if accepted. */
        val id: String,
        val type: String,
        val startAt: Long,
        val endAt: Long,
        /** The app that wrote it, as the user knows it ("Galaxy Wearable"). */
        val app: String,
    )

    val READ: String = HealthPermission.getReadPermission(ExerciseSessionRecord::class)

    /** The recording device's heart rate during an accepted workout ([heartRate]). */
    val HEART_READ: String = HealthPermission.getReadPermission(HeartRateRecord::class)

    /** The recording device's own figures for an accepted workout ([recorded]). */
    private val FIGURE_READS: Set<String> = setOf(
        HEART_READ,
        HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class),
        HealthPermission.getReadPermission(OxygenSaturationRecord::class),
    )

    /** What the Activity tab asks for: the reads, and background reading so a sync can notify. */
    val REQUEST: Set<String> = setOf(READ, HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND) + FIGURE_READS

    /** Whether reading can work at all on this phone right now (Health Connect there, not in source mode). */
    fun applies(c: Context): Boolean =
        !HealthConnectSource.isEnabled(c) && HealthConnectSdk.availability(c) == HealthConnectAvailability.AVAILABLE

    suspend fun granted(c: Context): Boolean = applies(c) && runCatching {
        READ in HealthConnectClient.getOrCreate(c).permissionController.getGrantedPermissions()
    }.getOrDefault(false)

    /** Every read this feature uses: the workouts, and the recording device's own figures. */
    suspend fun fullyGranted(c: Context): Boolean = applies(c) && runCatching {
        HealthConnectClient.getOrCreate(c).permissionController.getGrantedPermissions().containsAll(setOf(READ) + FIGURE_READS)
    }.getOrDefault(false)

    /** Workouts in [from]..[to] written by any app but PulseLoop. Empty when not allowed or unavailable. */
    suspend fun read(c: Context, from: Long, to: Long): List<Found> {
        if (!granted(c)) return emptyList()
        val client = HealthConnectClient.getOrCreate(c)
        val out = mutableListOf<Found>()
        var token: String? = null
        var pages = 0
        do {
            val response = client.readRecords(
                ReadRecordsRequest(
                    ExerciseSessionRecord::class,
                    TimeRangeFilter.between(Instant.ofEpochMilli(from), Instant.ofEpochMilli(to)),
                    pageSize = 200, pageToken = token,
                ),
            )
            response.records.forEach { r ->
                val pkg = r.metadata.dataOrigin.packageName
                if (pkg != c.packageName && r.endTime > r.startTime) {
                    out += Found(
                        id = HealthConnectSource.WORKOUT_ID_PREFIX + r.metadata.id,
                        type = HealthConnectSource.workoutType(r.exerciseType),
                        startAt = r.startTime.toEpochMilli(),
                        endAt = r.endTime.toEpochMilli(),
                        app = HealthConnectSource.label(c, pkg),
                    )
                }
            }
            token = response.pageToken
            pages++
        } while (token != null && pages < 5)
        return out
    }

    /**
     * What the app that recorded one workout wrote for its window, read from Health Connect under
     * **that app's package only** (never PulseLoop's own exports, never another app's). Each field is
     * null when the device wrote none or reading that type isn't allowed.
     */
    data class DeviceWorkout(
        /** The app's name as the user knows it ("Health Sync"). */
        val app: String,
        val heart: List<WorkoutHeart.Sample>,
        val totalKcal: Double? = null,
        val activeKcal: Double? = null,
        val steps: Int? = null,
        val distanceMeters: Double? = null,
        val spo2: List<Double> = emptyList(),
    ) {
        val isEmpty: Boolean get() = heart.isEmpty() && totalKcal == null && activeKcal == null &&
            steps == null && distanceMeters == null && spo2.isEmpty()
    }

    /**
     * The recording device's own figures for an accepted `hc-` workout: heart rate, calories, steps,
     * distance and SpO₂. Null when the id isn't another app's workout, Health Connect can't be read
     * right now (a background sync may not be allowed to), or the device wrote nothing for it.
     * 2026-12-03: a gym session the Huawei recorded at 114 bpm and 458 kcal read 77 bpm from two
     * JRing background readings, and its calories from the ring's estimate.
     */
    suspend fun recorded(c: Context, sessionId: String, from: Long, to: Long): DeviceWorkout? {
        if (!sessionId.startsWith(HealthConnectSource.WORKOUT_ID_PREFIX) || !applies(c) || to <= from) return null
        return runCatching {
            val client = HealthConnectClient.getOrCreate(c)
            val granted = client.permissionController.getGrantedPermissions()
            fun can(type: kotlin.reflect.KClass<out androidx.health.connect.client.records.Record>) =
                HealthPermission.getReadPermission(type) in granted
            val recordId = sessionId.removePrefix(HealthConnectSource.WORKOUT_ID_PREFIX)
            val pkg = client.readRecord(ExerciseSessionRecord::class, recordId).record.metadata.dataOrigin.packageName
            if (pkg == c.packageName) return null
            val origin = setOf(DataOrigin(pkg))
            val range = TimeRangeFilter.between(Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))

            val heart = mutableListOf<WorkoutHeart.Sample>()
            if (can(HeartRateRecord::class)) readAll(client, HeartRateRecord::class, range, origin) { r ->
                r.samples.forEach { s ->
                    val at = s.time.toEpochMilli()
                    if (at in from..to) heart += WorkoutHeart.Sample(at, s.beatsPerMinute.toDouble())
                }
            }
            val spo2 = mutableListOf<Double>()
            if (can(OxygenSaturationRecord::class)) readAll(client, OxygenSaturationRecord::class, range, origin) { r ->
                if (r.time.toEpochMilli() in from..to) spo2 += r.percentage.value
            }
            // Totals from raw records, each counted only for its share inside the window. Not the
            // aggregate API: it leaves out apps outside the user's Health Connect priority list, even
            // with this origin filter, and read Health Sync's steps as 0 (HealthConnectSpread).
            val bounds = listOf(from, to)
            suspend fun <T : androidx.health.connect.client.records.Record> total(
                type: kotlin.reflect.KClass<T>, value: (T) -> Triple<Long, Long, Double>,
            ): Double? {
                if (!can(type)) return null
                val spans = mutableListOf<com.pulseloop.health.source.HealthConnectSpread.Span>()
                readAll(client, type, range, origin) { r ->
                    val (a, b, v) = value(r)
                    spans += com.pulseloop.health.source.HealthConnectSpread.Span(a, b, v)
                }
                return com.pulseloop.health.source.HealthConnectSpread.spread(spans, bounds)[0].takeIf { it > 0 }
            }
            DeviceWorkout(
                app = HealthConnectSource.label(c, pkg),
                heart = heart.sortedBy { it.atMs },
                totalKcal = total(TotalCaloriesBurnedRecord::class) { Triple(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), it.energy.inKilocalories) },
                activeKcal = total(ActiveCaloriesBurnedRecord::class) { Triple(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), it.energy.inKilocalories) },
                steps = total(StepsRecord::class) { Triple(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), it.count.toDouble()) }
                    ?.let { kotlin.math.round(it).toInt() }?.takeIf { it > 0 },
                distanceMeters = total(DistanceRecord::class) { Triple(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), it.distance.inMeters) },
                spo2 = spo2,
            ).takeUnless { it.isEmpty }
        }.getOrNull()
    }

    private suspend fun <T : androidx.health.connect.client.records.Record> readAll(
        client: HealthConnectClient,
        type: kotlin.reflect.KClass<T>,
        range: TimeRangeFilter,
        origin: Set<DataOrigin>,
        each: (T) -> Unit,
    ) {
        var token: String? = null
        var pages = 0
        do {
            val response = client.readRecords(ReadRecordsRequest(type, range, dataOriginFilter = origin, pageSize = 1000, pageToken = token))
            response.records.forEach(each)
            token = response.pageToken
            pages++
        } while (token != null && pages < 10)
    }

    /**
     * An accepted `hc-` workout re-scored on the recording device's own figures. Null when they
     * can't be read now: the caller keeps what is stored rather than falling back to the ring
     * (a background sync can't always read Health Connect, and must not undo a foreground read).
     */
    suspend fun rescored(
        c: Context,
        db: com.pulseloop.data.PulseLoopDatabase,
        session: com.pulseloop.data.entity.ActivitySessionEntity,
        /** Already read by the caller, to save a second Health Connect read. */
        read: DeviceWorkout? = null,
    ): com.pulseloop.data.entity.ActivitySessionEntity? {
        val end = session.endedAt ?: return null
        val device = read ?: recorded(c, session.id, session.startedAt, end) ?: return null
        val profile = db.userProfileDao().get()
        val minutes = ((end - session.startedAt) / 1000.0 - session.totalPauseSeconds) / 60.0
        val resting = WorkoutHeart.restingCalories(minutes, profile?.sex, profile?.age, profile?.weightKg, profile?.heightCm)
        return withDevice(ActivityAggregates.recompute(db, session, device.heart), device, resting)
    }

    /**
     * The device's own totals laid over a recomputed session. Each one replaces the app's estimate
     * only where the device wrote it. Calories: its total; else its active plus the session's resting
     * share; else the estimate stands. Pure, for tests.
     */
    fun withDevice(
        s: com.pulseloop.data.entity.ActivitySessionEntity,
        d: DeviceWorkout,
        restingKcal: Double? = null,
    ): com.pulseloop.data.entity.ActivitySessionEntity {
        val total = d.totalKcal ?: d.activeKcal?.let { a -> restingKcal?.let { a + it } }
        return s.copy(
            calories = total ?: s.calories,
            activeCalories = d.activeKcal ?: s.activeCalories,
            steps = d.steps ?: s.steps,
            distanceMeters = if (s.useGps) s.distanceMeters else d.distanceMeters ?: s.distanceMeters,
            avgSpO2 = d.spo2.takeIf { it.isNotEmpty() }?.average() ?: s.avgSpO2,
            latestSpO2 = d.spo2.lastOrNull() ?: s.latestSpO2,
        )
    }

    /** Suggestions for [found], each offering its own type first. Pure, for tests. */
    fun proposals(found: List<Found>): List<ActivityDetection.Proposal> = found
        .filter { it.endAt - it.startAt >= 5 * 60_000L }
        .map { f ->
            ActivityDetection.Proposal(
                kind = when (f.type) {
                    "walk" -> ActivityDetection.Proposal.Kind.WALK
                    "run" -> ActivityDetection.Proposal.Kind.RUN
                    else -> ActivityDetection.Proposal.Kind.CARDIO
                },
                startAt = f.startAt,
                endAt = f.endAt,
                detail = trf("Recorded by {0}", f.app),
                guesses = listOf(f.type) + ActivityClassifier.TYPES.filter { it != f.type },
                external = ActivityDetection.External(f.id, f.app),
            )
        }

    /**
     * Ring-detected stretches that overlap a workout another device recorded are dropped: the
     * device's own record is the better answer for the same time.
     */
    fun withoutOverlaps(detected: List<ActivityDetection.Proposal>, external: List<ActivityDetection.Proposal>) =
        detected.filter { d -> external.none { e -> e.startAt < d.endAt && d.startAt < e.endAt } }
}
