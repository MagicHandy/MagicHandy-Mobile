// Adapted from internal/motion/holding.go at d8b484be.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.SemanticScore
import com.magichandy.mobile.core.score.holding
import kotlin.math.ceil

internal class HoldUnavailable : Exception()

/**
 * A shorter stroke may turn more often even at a lower requested pace. Try the original span too.
 */
internal fun fitHold(
    original: SemanticScore,
    outgoing: ContinuousPlan,
    pace: Int,
    model: HandyModel,
    manual: Boolean = false,
): Pair<LayeredScore, ContinuousPlan>? {
    if (original.high - original.low < 10) return null
    val narrow = original.holding(original.speed)
    val span = original.high - original.low
    val minimum = narrow.high - narrow.low
    if (outgoing.reversalsPerMillis <= 0.0) return null
    // One half-stroke is the travel between consecutive reversals. Try the width needed
    // at this model's requested travel rate before jumping to a much wider, slower band.
    val cadenceWidth =
        ceil(model.travelRate(pace) / (1000 * outgoing.reversalsPerMillis * fittingTolerance))
            .toInt()
            .coerceIn(minimum, span)
    for (width in listOf(minimum, cadenceWidth, (minimum + span) / 2, span).distinct().sorted()) {
        val lo = original.low + (span - width) / 2
        val score =
            if (manual) manualSweep(lo..lo + width, pace)
            else
                narrow.copy(
                    low = lo,
                    high = lo + width,
                    floor = width,
                    ceiling = width,
                    speed = pace,
                )
        val plan = compileLayered(score, model) ?: continue
        if (
            plan.reversalsPerMillis <= outgoing.reversalsPerMillis * fittingTolerance &&
                plan.peakTravelPerSecond <= outgoing.peakTravelPerSecond * fittingTolerance &&
                (plan.reversalsPerMillis < outgoing.reversalsPerMillis * .995 ||
                    plan.peakTravelPerSecond < outgoing.peakTravelPerSecond * .995)
        )
            return score to plan
    }
    return null
}

private const val fittingTolerance = 1.005
