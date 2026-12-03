// Adapted from internal/motion/stroke_playback.go at d8b484be.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.CommandedPosition
import com.magichandy.mobile.core.api.PositionCommand
import com.magichandy.mobile.core.ports.MotionBatch
import kotlin.time.Duration

/** Keep the predecessor of the current playhead and the immutable accepted tail across refills. */
internal data class AcceptedMotion(
    val stream: PlaybackStream,
    val origin: Duration,
    val points: List<PositionCommand>,
) {
    fun view(now: Duration, paused: Duration?): CommandedPosition {
        val at = ((paused ?: now) - origin).inWholeMilliseconds
        val first = preceding(at - 120)
        val end = (preceding(at + 375) + 2).coerceAtMost(points.size)
        val from = maxOf(first, preceding(at) - 12)
        return CommandedPosition(
            at,
            points.subList(from, minOf(end, from + 40)),
            paused != null || at >= points.last().millis,
        )
    }

    private fun preceding(at: Long): Int {
        val index = points.binarySearchBy(at) { it.millis }
        return if (index >= 0) index else (-index - 2).coerceAtLeast(0)
    }

    companion object {
        fun append(
            old: AcceptedMotion?,
            stream: PlaybackStream,
            origin: Duration,
            now: Duration,
            batch: MotionBatch,
            reversed: Boolean,
        ): AcceptedMotion {
            val previous = old?.takeIf { it.stream == stream }
            val retained =
                previous
                    ?.let { it.points.drop(it.preceding((now - origin).inWholeMilliseconds - 120)) }
                    .orEmpty()
            val low = batch.limits.strokeLow.value
            val width = batch.limits.strokeHigh.value - low
            return AcceptedMotion(
                stream,
                origin,
                retained +
                    batch.frames.map {
                        val mark = if (reversed) 100 - it.position.value else it.position.value
                        PositionCommand(it.timeMillis, low + width * mark / 100.0, low, low + width)
                    },
            )
        }
    }
}
