package com.pulseloop.health.source

/**
 * Totals from raw Health Connect records, spread over time slices by overlap. Pure, for tests.
 *
 * Why not Health Connect's own aggregate API: an aggregate counts only the apps in the user's
 * Health Connect data-priority list for that type, **even with a `DataOrigin` filter naming one
 * app**. A source like Health Sync that isn't in the Activity priority list reads 0 steps, 0 m and
 * 0 kcal that way, while its heart rate and sleep (read record by record) arrive fine. That was the
 * owner's "wearing the watch, 0 steps" (2026-12-06).
 */
object HealthConnectSpread {

    /** One record: a value over [startMs, endMs). An instant (start == end) counts in its slice. */
    data class Span(val startMs: Long, val endMs: Long, val value: Double)

    /**
     * Each span's value shared out over the slices it overlaps, in proportion to the time inside
     * each. [bounds] are ascending slice edges (n + 1 edges → n slices); time outside them is dropped,
     * so a record straddling the window counts only its share inside it.
     */
    fun spread(spans: List<Span>, bounds: List<Long>): DoubleArray {
        val n = (bounds.size - 1).coerceAtLeast(0)
        val out = DoubleArray(n)
        if (n == 0) return out
        for (s in spans) {
            if (s.value <= 0.0) continue
            if (s.endMs <= s.startMs) {
                val i = sliceOf(bounds, s.startMs) ?: continue
                out[i] += s.value
                continue
            }
            val length = (s.endMs - s.startMs).toDouble()
            var i = (sliceOf(bounds, s.startMs) ?: if (s.startMs < bounds[0]) 0 else continue)
            while (i < n && bounds[i] < s.endMs) {
                val overlap = minOf(s.endMs, bounds[i + 1]) - maxOf(s.startMs, bounds[i])
                if (overlap > 0) out[i] += s.value * overlap / length
                i++
            }
        }
        return out
    }

    /** Edges every [sliceMs] from [from] (floored to the slice grid) to [to] and beyond, inclusive. */
    fun grid(from: Long, to: Long, sliceMs: Long): List<Long> {
        val start = from / sliceMs * sliceMs
        val edges = ArrayList<Long>()
        var t = start
        while (t < to) { edges += t; t += sliceMs }
        edges += t
        return edges
    }

    private fun sliceOf(bounds: List<Long>, t: Long): Int? {
        if (t < bounds.first() || t >= bounds.last()) return null
        var lo = 0
        var hi = bounds.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (bounds[mid] <= t) lo = mid else hi = mid - 1
        }
        return lo
    }
}
