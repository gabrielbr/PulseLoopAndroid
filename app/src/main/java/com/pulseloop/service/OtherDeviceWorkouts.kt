package com.pulseloop.service

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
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

    /** What the Activity tab asks for: the reads, and background reading so a sync can notify. */
    val REQUEST: Set<String> = setOf(READ, HEART_READ, HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)

    /** Whether reading can work at all on this phone right now (Health Connect there, not in source mode). */
    fun applies(c: Context): Boolean =
        !HealthConnectSource.isEnabled(c) && HealthConnectSdk.availability(c) == HealthConnectAvailability.AVAILABLE

    suspend fun granted(c: Context): Boolean = applies(c) && runCatching {
        READ in HealthConnectClient.getOrCreate(c).permissionController.getGrantedPermissions()
    }.getOrDefault(false)

    /** Both reads this feature uses: the workouts, and the recording device's heart rate. */
    suspend fun fullyGranted(c: Context): Boolean = applies(c) && runCatching {
        HealthConnectClient.getOrCreate(c).permissionController.getGrantedPermissions().containsAll(setOf(READ, HEART_READ))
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

    /** The recording app's heart rate for one workout, and the app's name as the user knows it. */
    data class DeviceHeart(val app: String, val samples: List<WorkoutHeart.Sample>)

    /**
     * Heart rate the app that recorded [sessionId] (an `hc-` workout) wrote for its window, read
     * from Health Connect under **that app's package only** — never PulseLoop's own exports, never
     * another app's. Null when the id isn't another app's workout, reading isn't allowed (or not in
     * the background right now), or that app wrote no heart rate. 2026-12-03: a 57-minute gym
     * session the Huawei recorded at 114 bpm average read 77 from two JRing background readings.
     */
    suspend fun heartRate(c: Context, sessionId: String, from: Long, to: Long): DeviceHeart? {
        if (!sessionId.startsWith(HealthConnectSource.WORKOUT_ID_PREFIX) || !applies(c) || to <= from) return null
        return runCatching {
            val client = HealthConnectClient.getOrCreate(c)
            if (HEART_READ !in client.permissionController.getGrantedPermissions()) return null
            val recordId = sessionId.removePrefix(HealthConnectSource.WORKOUT_ID_PREFIX)
            val pkg = client.readRecord(ExerciseSessionRecord::class, recordId).record.metadata.dataOrigin.packageName
            if (pkg == c.packageName) return null
            val samples = mutableListOf<WorkoutHeart.Sample>()
            var token: String? = null
            var pages = 0
            do {
                val response = client.readRecords(
                    ReadRecordsRequest(
                        HeartRateRecord::class,
                        TimeRangeFilter.between(Instant.ofEpochMilli(from), Instant.ofEpochMilli(to)),
                        dataOriginFilter = setOf(DataOrigin(pkg)), pageSize = 1000, pageToken = token,
                    ),
                )
                response.records.forEach { r ->
                    r.samples.forEach { s ->
                        val at = s.time.toEpochMilli()
                        if (at in from..to) samples += WorkoutHeart.Sample(at, s.beatsPerMinute.toDouble())
                    }
                }
                token = response.pageToken
                pages++
            } while (token != null && pages < 10)
            samples.takeIf { it.isNotEmpty() }?.let { DeviceHeart(HealthConnectSource.label(c, pkg), it.sortedBy { s -> s.atMs }) }
        }.getOrNull()
    }

    /**
     * An accepted `hc-` workout re-scored on the recording app's heart rate. Null when that heart
     * rate can't be read now: the caller keeps what is stored rather than falling back to the ring
     * (a background sync can't always read Health Connect, and must not undo a foreground read).
     */
    suspend fun rescored(
        c: Context,
        db: com.pulseloop.data.PulseLoopDatabase,
        session: com.pulseloop.data.entity.ActivitySessionEntity,
    ): com.pulseloop.data.entity.ActivitySessionEntity? {
        val end = session.endedAt ?: return null
        val heart = heartRate(c, session.id, session.startedAt, end) ?: return null
        return ActivityAggregates.recompute(db, session, heart.samples)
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
