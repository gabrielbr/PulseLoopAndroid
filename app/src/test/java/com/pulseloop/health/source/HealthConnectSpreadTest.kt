package com.pulseloop.health.source

import com.pulseloop.health.source.HealthConnectSpread.Span
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthConnectSpreadTest {
    private val q = 900_000L

    @Test fun aRecordInsideOneSliceCountsWhole() {
        val out = HealthConnectSpread.spread(listOf(Span(60_000, 120_000, 500.0)), listOf(0, q, 2 * q))
        assertArrayEquals(doubleArrayOf(500.0, 0.0), out, 1e-9)
    }

    @Test fun aRecordAcrossTwoSlicesIsSharedByTime() {
        // 5–35 min: 10 min in the first slice, 15 in the second, 5 in the third.
        val out = HealthConnectSpread.spread(listOf(Span(5 * 60_000L, 35 * 60_000L, 300.0)), listOf(0, q, 2 * q, 3 * q))
        assertArrayEquals(doubleArrayOf(100.0, 150.0, 50.0), out, 1e-9)
    }

    @Test fun timeOutsideTheWindowIsDropped() {
        // A whole-day record of 8000 steps; the window holds 6 of its 24 hours.
        val day = 86_400_000L
        val out = HealthConnectSpread.spread(listOf(Span(0, day, 8000.0)), listOf(18 * 3_600_000L, day))
        assertEquals(2000.0, out[0], 1e-9)
    }

    @Test fun instantsLandInTheirSlice() {
        val out = HealthConnectSpread.spread(listOf(Span(q + 1, q + 1, 7.0)), listOf(0, q, 2 * q))
        assertArrayEquals(doubleArrayOf(0.0, 7.0), out, 1e-9)
    }

    @Test fun gridIsFlooredAndCoversTheEnd() {
        assertEquals(listOf(0L, q, 2 * q), HealthConnectSpread.grid(10L, q + 5, q))
    }
}
