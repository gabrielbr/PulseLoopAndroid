package com.pulseloop.service

import com.pulseloop.data.entity.ActivitySessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A workout another device recorded takes that device's own figures where it wrote them (2026-12-03). */
class OtherDeviceWorkoutsFiguresTest {
    private val session = ActivitySessionEntity(
        id = "hc-1", type = "gym", statusRaw = "finished", startedAt = 0, endedAt = 57 * 60_000L,
        useGps = false, calories = 210.0, avgSpO2 = null,
    )
    private fun device(total: Double? = null, active: Double? = null, steps: Int? = null, spo2: List<Double> = emptyList(), distance: Double? = null) =
        OtherDeviceWorkouts.DeviceWorkout("Health Sync", emptyList(), total, active, steps, distance, spo2)

    @Test fun theOwnersGymSession() {
        val s = OtherDeviceWorkouts.withDevice(session, device(total = 458.0, active = 379.0, steps = 1203, spo2 = listOf(97.0, 98.0)))
        assertEquals(458.0, s.calories!!, 0.0)
        assertEquals(379.0, s.activeCalories!!, 0.0)
        assertEquals(1203, s.steps)
        assertEquals(97.5, s.avgSpO2!!, 0.0)
        assertEquals(98.0, s.latestSpO2!!, 0.0)
    }

    @Test fun activeOnlyAddsTheRestingShare() {
        val s = OtherDeviceWorkouts.withDevice(session, device(active = 379.0), restingKcal = 79.0)
        assertEquals(458.0, s.calories!!, 0.0)
    }

    @Test fun whatTheDeviceDidNotWriteKeepsTheEstimate() {
        val s = OtherDeviceWorkouts.withDevice(session, device(steps = 900))
        assertEquals(210.0, s.calories!!, 0.0)
        assertNull(s.activeCalories)
        assertNull(s.avgSpO2)
    }

    @Test fun aGpsRouteKeepsItsOwnDistance() {
        val gps = session.copy(useGps = true, distanceMeters = 5000.0)
        assertEquals(5000.0, OtherDeviceWorkouts.withDevice(gps, device(distance = 4800.0)).distanceMeters!!, 0.0)
        assertEquals(4800.0, OtherDeviceWorkouts.withDevice(session, device(distance = 4800.0)).distanceMeters!!, 0.0)
    }
}
