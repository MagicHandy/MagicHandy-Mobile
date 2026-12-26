// Ported from internal/motion/{vibration,vibration_phrase}.go at 30ec7bcf.
package com.magichandy.mobile.core.score

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt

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
        val rawBeat = at.toInt()
        if (restPercent > 0 && rawBeat >= beats) return 0.0
        val beat = rawBeat.coerceAtMost(beats - 1)
        val phase = (at - beat).coerceIn(0.0, 1.0)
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

    /**
     * Estimates distinct quantized motor levels in the settled second cycle and whether multi-beat
     * accents collapse after motor quantization (desktop v1.2, `vibration_entry.go`). Planning
     * feedback only; the transport still enforces limits and hysteresis at write time.
     */
    internal fun previewCycle(steps: Int, maxPercent: Int): Pair<Int, Boolean> {
        if (!cyclic || steps <= 0 || maxPercent <= 0) return 0 to false
        val ceiling = maxPercent / 100.0
        val accented = beats > 1 && accent != VibrationAccent.Even
        val window = ceil(periodSeconds * 1000).toLong()
        var fewest = Int.MAX_VALUE
        var merged = false
        for (offset in listOf(0L, 25L, 50L, 75L)) {
            val peaks = IntArray(beats)
            val seen = HashSet<Int>()
            var step = -1
            var ms = offset
            while (ms < 2 * window) {
                val drive = level(ms, 0.0)
                step =
                    quantizeVibration(
                        if (drive < 0.02) 0.0 else drive * ceiling,
                        steps,
                        step,
                        ceiling,
                    )
                if (ms >= window) {
                    seen += step
                    if (accented) {
                        val phase = ms % window
                        val i = (phase / beatMillis).toInt()
                        if (i in 0 until beats) peaks[i] = maxOf(peaks[i], step)
                    }
                }
                ms += 100
            }
            fewest = minOf(fewest, seen.size)
            if (accented && accentCollapsed(peaks)) merged = true
        }
        return (if (fewest == Int.MAX_VALUE) 0 else fewest) to merged
    }

    private fun accentCollapsed(peaks: IntArray): Boolean {
        for (i in 1 until beats) {
            when (accent) {
                VibrationAccent.Build -> if (peaks[i] <= peaks[i - 1]) return true
                VibrationAccent.Fade -> if (peaks[i] >= peaks[i - 1]) return true
                VibrationAccent.First -> if (peaks[i] >= peaks[0]) return true
                VibrationAccent.Even -> Unit
            }
        }
        return false
    }
}

/** Quantizes a normalized drive [level] onto a motor with [steps] under [cap] with hysteresis. */
public fun quantizeVibration(level: Double, steps: Int, last: Int, cap: Double): Int {
    if (level <= 0 || steps <= 0) return 0
    val target = level.coerceIn(0.0, 1.0) * steps
    val nearest = if (last < 0 || abs(target - last) > 0.75) target.roundToInt() else last
    val top = floor(cap.coerceIn(0.0, 1.0) * steps + 1e-9).toInt()
    return nearest.coerceIn(minOf(1, top), top)
}
