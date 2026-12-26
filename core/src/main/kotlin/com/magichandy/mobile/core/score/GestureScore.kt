// Ported from internal/motion/{flow,gesture,gesture_field}.go at 30ec7bcf.
package com.magichandy.mobile.core.score

import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class SweepDirection {
    Even,
    Tip,
    Base,
}

/** Semantic generator parameters. A score contains no transport positions or stream timestamps. */
internal data class GestureScore(
    override val low: Int = 5,
    override val high: Int = 95,
    override val speed: Int = 25,
    val memoryCycles: Int = 8,
    val seed: UInt = 17u,
    val cycles: Int = 64,
    val focus: Int = 50,
    val width: Int = 25,
    val mix: Int = 40,
    val roam: Int = 100,
    val faster: SweepDirection = SweepDirection.Even,
    val contrast: Int = 0,
    val inertia: Int = 25,
    val rebounds: Int = 0,
    val decay: Int = 60,
    val variation: Int = 50,
) : SemanticScore {
    init {
        require(low in 0..90 && high in low + 10..100 && speed in 1..100)
        require(width in 10..high - low && cycles in 2..64 && memoryCycles in 2..32 && seed != 0u)
        require(focus in 0..100 && mix in 0..100 && roam in 0..100 && contrast in 0..80)
        require(inertia in 0..100 && rebounds in 0..4 && decay in 25..85 && variation in 0..100)
    }

    /**
     * Checks whether the requested rebound group changes at least one cycle's local width above the
     * 10-point travel floor (desktop v1.2, `ReboundsAffectTravel`). Diagnostic for new edits only.
     */
    fun reboundsAffectTravel(): Boolean {
        if (rebounds <= 0 || mix <= 0) return false
        val memory = maxOf(2, memoryCycles / 2)
        val variationFraction = variation / 100.0
        val widths =
            DoubleArray(cycles) {
                maxOf(
                    10.0,
                    width *
                        (1 -
                            0.25 *
                                variationFraction *
                                gestureDrift(seed, cycles, memory, it.toDouble(), 0x75319u)),
                )
            }
        val impulse =
            DoubleArray(cycles) { gestureDrift(seed, cycles, memory, it.toDouble(), 0x75ea1u) }
        var scale = 1.0
        var remaining = 0
        repeat(cycles * 3) { step ->
            val i = step % cycles
            if (
                remaining == 0 &&
                    impulse[i] > impulse[(i + cycles - 1) % cycles] &&
                    impulse[i] >= impulse[(i + 1) % cycles]
            )
                remaining = rebounds
            if (remaining > 0) {
                val next = scale * decay / 100
                if (widths[i] * next >= 10) {
                    return true
                }
                remaining = 0
            } else scale += (1 - scale) * 0.45
        }
        return false
    }
}

private fun gestureNoise(seed: UInt, index: UInt): Double {
    var x = seed xor (index * 0x9e3779b9u)
    x = (x xor (x shr 16)) * 0x7feb352du
    x = (x xor (x shr 15)) * 0x846ca68bu
    return (x xor (x shr 16)).toDouble() / UInt.MAX_VALUE.toDouble()
}

private fun gestureDrift(seed: UInt, cycles: Int, memory: Int, u: Double, salt: UInt): Double {
    val knots = maxOf(2, (cycles.toDouble() / memory).roundToInt())
    fun field(count: Int, key: UInt): Double {
        val phase = gestureNoise(key, 0xf00du)
        val raw = u * count / cycles + phase
        val x = raw - floor(raw / count) * count
        val i = floor(x).toInt()
        val f = x - i
        val smooth = f * f * f * f * (35 + f * (-84 + f * (70 - 20 * f)))
        val left = gestureNoise(key, i.toUInt())
        return left + (gestureNoise(key, ((i + 1) % count).toUInt()) - left) * smooth
    }
    return 0.8 * field(knots, seed xor salt) + 0.2 * field(knots * 2, seed xor salt xor 0xc2b2ae35u)
}
