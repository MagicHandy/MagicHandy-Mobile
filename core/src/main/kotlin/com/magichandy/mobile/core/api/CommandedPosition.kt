package com.magichandy.mobile.core.api

/** A position the device accepted, in physical stroke coordinates on the run's stream clock. */
public data class PositionCommand(
    public val millis: Long,
    public val percent: Double,
    public val strokeLow: Int = 0,
    public val strokeHigh: Int = 100,
)

/**
 * Read-only bracket of accepted commands for one display. Elapsed offsets are local to this read.
 */
public data class CommandedPosition(
    public val playheadMillis: Long,
    public val points: List<PositionCommand>,
    public val frozen: Boolean,
) {
    init {
        require(
            points.isNotEmpty() &&
                points.size <= 40 &&
                points.zipWithNext().all { (a, b) -> a.millis < b.millis }
        )
    }

    /** Range in effect at the current playhead, as encoded with the accepted command. */
    public val strokeRange: IntRange
        get() {
            val point = points.lastOrNull { it.millis <= playheadMillis } ?: points.first()
            return point.strokeLow..point.strokeHigh
        }

    /** Interpolate between accepted points and hold the endpoint when the evidence expires. */
    public fun percentAfter(elapsedMillis: Long): Double {
        val at = playheadMillis + if (frozen) 0L else elapsedMillis.coerceAtLeast(0)
        val next = points.indexOfFirst { it.millis >= at }
        if (next < 0) return points.last().percent
        if (next == 0) return points.first().percent
        val a = points[next - 1]
        val b = points[next]
        return a.percent + (b.percent - a.percent) * (at - a.millis) / (b.millis - a.millis)
    }
}
