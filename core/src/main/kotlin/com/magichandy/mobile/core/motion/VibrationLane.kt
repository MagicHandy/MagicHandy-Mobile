// Phase continuity for vibration phrases, following desktop ADR 0078.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DeviceOutput
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.VibrationMode
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class VibrationLane(val envelope: VibrationEnvelope, val since: Duration) {
    // Per assignment. Timed output writes, planning takes a bounded snapshot.
    val feedback = VibrationFeedback()
}

internal class VibrationFeedback {
    private val recent = MutableStateFlow<Map<DeviceId, List<Int>>>(emptyMap())

    fun observe(id: DeviceId, level: Int, rest: Boolean) {
        recent.update { old ->
            val sample = if (rest) -1 else level
            old + (id to (old[id].orEmpty() + sample).takeLast(80))
        }
    }

    fun snapshot(id: DeviceId): Pair<Int, Int>? {
        val levels = recent.value[id] ?: return null
        var previous = 0
        var run = 0
        var longest = 0
        for (value in levels) {
            run =
                when {
                    value <= 0 -> 0
                    value == previous -> run + 1
                    else -> 1
                }
            longest = maxOf(longest, run)
            previous = value
        }
        return levels.filter { it > 0 }.distinct().size to longest
    }
}

/** Match Follow to the most recently submitted scalar when changing to an independent cycle. */
internal fun EngineState.nextVibration(target: VibrationEnvelope, now: Duration): VibrationLane {
    val sample =
        if (
            target.cyclic && (vibration == null || vibration.envelope.mode == VibrationMode.Follow)
        ) {
            members.firstNotNullOfOrNull { id ->
                val output = owners[id]?.feedback?.value as? DeviceOutput.Level
                output
                    ?.takeIf { it.max.value > 0 }
                    ?.let { it.level.value.toDouble() / it.max.value }
            }
        } else null
    return vibration.next(target, now, sample)
}

internal fun VibrationLane?.next(
    target: VibrationEnvelope,
    now: Duration,
    followLevel: Double? = null,
): VibrationLane {
    val pattern = target.copy(restart = false)
    if (target.restart || this == null && followLevel == null) return VibrationLane(pattern, now)
    if (this != null && envelope == pattern) return this
    if (!pattern.cyclic) return VibrationLane(pattern, now)

    val level: Double
    val slope: Double
    if (this == null || envelope.mode == VibrationMode.Follow) {
        level = followLevel ?: return VibrationLane(pattern, now)
        slope = 0.0
    } else {
        val elapsed = (now - since).inWholeMilliseconds
        level = envelope.level(elapsed, 0.0)
        slope = envelope.level(elapsed + 10, 0.0) - level
    }
    // Search one beat at edit time. Never skip the opening peak of a multi-beat or rested group.
    val span =
        if (pattern.beats > 1 || pattern.restPercent > 0)
            pattern.beatMillis * pattern.risePercent / 100
        else pattern.beatMillis
    val offset =
        (0..256).minBy { step ->
            val at = (step * span / 256).toLong()
            val value = pattern.level(at, 0.0)
            val delta = pattern.level(at + 10, 0.0) - value
            val directionPenalty =
                when {
                    delta * slope < 0 -> 0.01
                    slope == 0.0 && delta < 0 -> 0.005
                    else -> 0.0
                }
            abs(value - level) + directionPenalty
        }
    return VibrationLane(pattern, now - (offset * span / 256).toLong().milliseconds)
}
