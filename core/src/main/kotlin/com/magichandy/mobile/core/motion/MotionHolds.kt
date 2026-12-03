// Adapted from internal/motion/holding.go at d8b484be.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionHold
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.ports.Clock
import com.magichandy.mobile.core.ports.Epoch
import com.magichandy.mobile.core.score.TempoPlan
import com.magichandy.mobile.core.score.TempoScore
import kotlin.math.floor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class MotionHolds(
    private val current: MutableStateFlow<EngineState>,
    private val clock: Clock,
) {
    fun setEdge(
        expected: Epoch,
        enabled: Boolean,
        previous: Int = 25,
        source: MotionSource = MotionSource.You,
        entry: Int? = null,
    ) {
        current.update { s ->
            val now = clock.elapsed()
            val next = s.edgeTempo(expected, enabled, now)
            val pace =
                (entry ?: floor(previous * 0.4 + 0.5).toInt()).coerceIn(
                    1,
                    minOf(20, previous.coerceAtLeast(1)),
                )
            if (next.edgeRequested == s.edgeRequested) s
            else
                next.copy(
                    tempo =
                        if (enabled && next.tempo != null && s.tempo != null)
                            TempoLane(
                                TempoPlan(
                                    TempoScore.steady(pace),
                                    s.tempo.plan.level((now - s.tempo.since).inWholeMilliseconds),
                                ),
                                now,
                                source,
                            )
                        else next.tempo,
                    edgeRevision = s.edgeRevision + 1,
                    edgeMarks = emptyMap(),
                    adjustingHold = false,
                    pendingEditAt = clock.elapsed(),
                    hold =
                        if (enabled)
                            MotionHold(
                                HoldPhase.Queued,
                                Percent(previous.coerceIn(1, 100)),
                                Percent(pace),
                                source,
                            )
                        else
                            s.hold?.copy(
                                phase = HoldPhase.Returning,
                                departingPace = s.hold.holdPace,
                            ),
                )
        }
    }

    fun holdMark(stream: PlaybackStream, revision: Long, owners: Set<DeviceId>, settled: Boolean) {
        current.update { s ->
            val hold = s.hold
            if (
                hold == null ||
                    hold.phase == HoldPhase.Unavailable ||
                    s.edgeRevision != revision ||
                    !s.plays(stream) ||
                    owners.isEmpty()
            )
                return@update s
            val stage = if (settled) HoldPhase.Holding else HoldPhase.Slowing
            if (owners.all { s.edgeMarks[it] == HoldPhase.Holding || s.edgeMarks[it] == stage })
                return@update s
            val marks =
                s.edgeMarks +
                    owners.associateWith { id ->
                        if (s.edgeMarks[id] == HoldPhase.Holding) HoldPhase.Holding else stage
                    }
            val reached = s.members.all { marks[it] == HoldPhase.Holding }
            val updated =
                when {
                    !s.edgeRequested -> hold.takeUnless { reached }
                    reached -> hold.copy(phase = HoldPhase.Holding)
                    marks.keys.containsAll(s.members) -> hold.copy(phase = HoldPhase.Slowing)
                    else -> hold
                }
            s.copy(hold = updated, edgeMarks = marks)
        }
    }

    fun declineHold(stream: PlaybackStream, revision: Long) {
        current.update { s ->
            if (!s.plays(stream) || s.edgeRevision != revision) s
            else
                s.edgeTempo(s.epoch, false, clock.elapsed())
                    .copy(
                        edgeRequested = false,
                        hold = s.hold?.copy(phase = HoldPhase.Unavailable),
                        edgeRevision = revision + 1,
                        edgeMarks = emptyMap(),
                    )
        }
    }

    fun nudgePending(expected: Epoch, revision: Long, pending: Boolean) {
        current.update {
            if (it.epoch == expected && it.edgeRevision == revision)
                it.copy(adjustingHold = pending)
            else it
        }
    }

    fun nudge(expected: Epoch, revision: Long, pace: Int): Boolean {
        while (true) {
            val s = current.value
            val hold = s.hold ?: return false
            if (
                s.epoch != expected ||
                    s.edgeRevision != revision ||
                    s.pausedPosition != null ||
                    !s.edgeRequested ||
                    hold.phase != HoldPhase.Holding ||
                    pace !in 1..hold.returnPace.value
            )
                return false
            val now = clock.elapsed()
            val tempo =
                s.tempo?.let { lane ->
                    TempoLane(
                        TempoPlan(
                            TempoScore.steady(pace),
                            lane.plan.level((now - lane.since).inWholeMilliseconds),
                        ),
                        now,
                        lane.source,
                    )
                }
            val next =
                s.copy(
                    tempo = tempo,
                    edgeRevision = revision + 1,
                    edgeMarks = emptyMap(),
                    adjustingHold = false,
                    pendingEditAt = now,
                    hold =
                        hold.copy(
                            phase = HoldPhase.Queued,
                            departingPace = hold.holdPace,
                            holdPace = Percent(pace),
                        ),
                )
            if (current.compareAndSet(s, next)) return true
        }
    }
}
