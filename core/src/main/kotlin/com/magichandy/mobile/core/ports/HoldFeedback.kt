package com.magichandy.mobile.core.ports

import com.magichandy.mobile.core.api.EntryId
import kotlinx.serialization.Serializable

/** A human mechanical action is anchored to the last committed message at the button press. */
@Serializable
public data class HoldObservation(
    public val preceding: EntryId?,
    public val pace: Int,
    public val still: Boolean,
)

/** An acknowledged human-requested change to the moving hold, scoped to the output family. */
@Serializable
public data class HoldAdjustment(
    public val from: Int,
    public val to: Int,
    public val nativeTempo: Boolean,
)

/** Bounded observations and applied adjustments belonging to one saved conversation. */
@Serializable
public data class HoldFeedback(
    public val observations: List<HoldObservation> = emptyList(),
    public val adjustments: List<HoldAdjustment> = emptyList(),
) {
    public fun observed(value: HoldObservation): HoldFeedback {
        val same =
            (observations.filter { it.still == value.still } + value).takeLast(
                if (value.still) 1 else 2
            )
        return copy(observations = observations.filter { it.still != value.still } + same)
    }

    public fun adjusted(value: HoldAdjustment): HoldFeedback =
        copy(
            adjustments =
                adjustments.filter { it.nativeTempo != value.nativeTempo } +
                    (adjustments.filter { it.nativeTempo == value.nativeTempo } + value).takeLast(4)
        )
}
