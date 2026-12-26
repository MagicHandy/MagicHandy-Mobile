// Ported from internal/motion/{vibration,vibration_phrase}.go at 30ec7bcf.
package com.magichandy.mobile.core.score

import kotlin.math.PI
import kotlin.math.cos

/** Modes authored by the Advanced contract. Percent values are fractions of the user's ceiling. */
public enum class VibrationMode {
    Follow,
    Off,
    Steady,
    Wave,
    Pulse,
}

/** Peak progression within a group of beats. */
public enum class VibrationAccent {
    Even,
    First,
    Build,
    Fade,
}

/**
 * A period includes all [beats] and the trailing [restPercent] at [low]. [risePercent] places each
 * peak within its beat. [restart] is a one-shot instruction.
 */
public data class VibrationEnvelope(
    public val mode: VibrationMode,
    public val low: Int,
    public val high: Int,
    public val periodSeconds: Double,
    public val beats: Int = 1,
    public val restPercent: Int = 0,
    public val risePercent: Int = 50,
    public val accent: VibrationAccent = VibrationAccent.Even,
    public val restart: Boolean = false,
) {
    internal val cyclic
        get() = mode == VibrationMode.Wave || mode == VibrationMode.Pulse

    internal val beatMillis
        get() = periodSeconds * 10 * (100 - restPercent) / beats

    init {
        if (!cyclic)
            require(
                beats == 1 &&
                    restPercent == 0 &&
                    risePercent == 50 &&
                    accent == VibrationAccent.Even &&
                    !restart
            )
        require(low in 0..high && high <= 100 && periodSeconds.isFinite())
        when (mode) {
            VibrationMode.Off -> require(low == 0 && high == 0 && periodSeconds == 0.0)
            VibrationMode.Follow -> require(periodSeconds == 0.0)
            VibrationMode.Steady -> require(low == high && periodSeconds == 0.0)
            VibrationMode.Wave,
            VibrationMode.Pulse -> {
                require(periodSeconds in 0.5..30.0 && beats in 1..6 && restPercent in 0..75)
                require(beatMillis >= 500.0 - 1e-8 && risePercent in 20..80)
                require(beats > 1 || accent == VibrationAccent.Even)
            }
        }
    }

    /** Zero-range Follow inherits motion. The scalar lane suppresses drive below two percent. */
    internal val canStartSolo: Boolean
        get() = mode == VibrationMode.Follow && high == 0 || high >= 2

    /** Sample the requested drive without raising the saved hardware ceiling. */
    public fun level(elapsedMillis: Long, follow: Double): Double {
        val fraction =
            when (mode) {
                VibrationMode.Off -> return 0.0
                VibrationMode.Steady -> return high / 100.0
                VibrationMode.Follow -> {
                    val motion = follow.coerceIn(0.0, 1.0)
                    if (high == 0) return motion
                    motion
                }
                VibrationMode.Wave,
                VibrationMode.Pulse -> phrase(elapsedMillis.coerceAtLeast(0))
            }
        return (low + (high - low) * fraction) / 100.0
    }

    private fun phrase(elapsedMillis: Long): Double {
        val at = (elapsedMillis % (periodSeconds * 1000)) / beatMillis
        val beat = at.toInt()
        if (beat >= beats) return 0.0
        val phase = at - beat
        val rise = risePercent / 100.0
        val progress = if (phase < rise) phase / rise else (1 - phase) / (1 - rise)
        val wave = (1 - cos(PI * progress)) / 2
        val x = ((wave - 0.25) * 2).coerceIn(0.0, 1.0)
        val shape = if (mode == VibrationMode.Pulse) x * x * (3 - 2 * x) else wave
        val peak =
            when (accent) {
                VibrationAccent.Even -> 1.0
                VibrationAccent.First -> if (beat == 0) 1.0 else 0.55
                VibrationAccent.Build -> 0.4 + 0.6 * beat / (beats - 1)
                VibrationAccent.Fade -> 1.0 - 0.6 * beat / (beats - 1)
            }
        return shape * peak
    }
}
