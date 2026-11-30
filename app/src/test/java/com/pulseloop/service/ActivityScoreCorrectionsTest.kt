package com.pulseloop.service

import com.pulseloop.data.entity.AccuracyCorrectionEntity
import com.pulseloop.data.entity.ActivityBucketEntity
import com.pulseloop.data.entity.ActivityDailyEntity
import com.pulseloop.health.accuracy.ComparisonMetric
import com.pulseloop.health.accuracy.Corrections
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * The score reads steps the way the Today card shows them. On 2026-11-30 the card read the corrected
 * 8,080 while the score's "Daily goal" said 4,927 of 8,000: the ring's raw count.
 */
class ActivityScoreCorrectionsTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 11, 30).atStartOfDay(zone).toInstant().toEpochMilli()
    private val day = 86_400_000L
    private val stepsScale = Corrections("ring", mapOf(ComparisonMetric.STEPS to AccuracyCorrectionEntity(
        deviceKey = "ring", metric = ComparisonMetric.STEPS.name, kind = AccuracyCorrectionEntity.KIND_SCALE,
        value = 1.64, fittedValue = 1.64, fromCheckId = "c",
    )))

    private fun inputs(c: Corrections) = ActivityScore.inputsFrom(
        daily = listOf(ActivityDailyEntity(date = today, steps = 4927), ActivityDailyEntity(date = today - day, steps = 5000)),
        buckets = listOf(ActivityBucketEntity(startEpoch = today + 9 * 3_600_000L, date = today, steps = 100)),
        corrections = c, goal = 8000, workouts = emptyList(),
        todayStart = today, now = today + 19 * 3_600_000L, zone = zone,
    )

    @Test fun stepsAreCorrectedLikeTheTodayCard() {
        val i = inputs(stepsScale)
        assertEquals(8080, i.stepsToday)
        assertEquals(listOf(8200), i.pastDailySteps)
        assertEquals(164, i.todayBuckets.single().second)
        // "Daily goal" then reads met, as the Today card does.
        assertEquals(100, ActivityScore.dailyGoal(i)!!.score)
    }

    @Test fun withoutACorrectionNothingChanges() {
        val i = inputs(Corrections.NONE)
        assertEquals(4927, i.stepsToday)
        assertEquals(listOf(5000), i.pastDailySteps)
    }
}
