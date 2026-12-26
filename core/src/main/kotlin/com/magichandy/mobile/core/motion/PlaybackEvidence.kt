// Adapted from internal/motion/stroke_playback.go at d8b484be.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.CommandedPosition
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.RefillSample
import com.magichandy.mobile.core.ports.Clock
import com.magichandy.mobile.core.ports.DeviceTransport
import com.magichandy.mobile.core.ports.MotionBatch
import kotlin.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class PlaybackEvidence(
    private val current: MutableStateFlow<EngineState>,
    private val clock: Clock,
) {
    fun commandedPosition(id: DeviceId): CommandedPosition? {
        val s = current.value
        val direct = s.owners[id]?.linearReceipt?.value
        if (
            direct != null &&
                id in s.members &&
                s.epoch == direct.epoch &&
                direct.generation == s.streamGeneration - (if (s.pausedPosition != null) 1 else 0)
        ) {
            val at = ((s.pausedAt ?: clock.elapsed()) - direct.origin).inWholeMilliseconds
            return CommandedPosition(
                at,
                listOf(direct.start, direct.end),
                s.pausedPosition != null || at >= direct.end.millis,
            )
        }
        val track = s.acceptedMotion[id] ?: return null
        val paused = s.pausedAt.takeIf { s.pausedPosition != null }
        if (
            id !in s.members ||
                track.stream.epoch != s.epoch ||
                track.stream.generation != s.streamGeneration - (if (paused != null) 1 else 0)
        )
            return null
        return track.view(clock.elapsed(), paused)
    }

    fun acceptedBatch(
        stream: PlaybackStream,
        owners: List<DeviceTransport>,
        batch: MotionBatch,
        origin: Duration,
        margin: Long?,
        pace: AppliedPace?,
    ) {
        val now = clock.elapsed()
        current.update { s ->
            if (!s.plays(stream)) return@update s
            val tracks =
                owners
                    .filter { it.bufferedTiming != null && it.startupPosition != null }
                    .associate { owner ->
                        val id = owner.device.id
                        id to
                            AcceptedMotion.append(
                                s.acceptedMotion[id],
                                stream,
                                origin,
                                now,
                                batch,
                                owner.startupPosition?.reversed == true,
                            )
                    }
            val end = batch.frames.last().timeMillis
            val edit =
                s.pendingEditAt?.takeIf {
                    batch.targetRevision == s.edgeRevision && batch.handoffMillis <= end
                }
            val sample =
                RefillSample(
                    end,
                    margin,
                    batch.frames.size,
                    edit?.let { (now - it).inWholeMilliseconds },
                    edit?.let { (origin - it).inWholeMilliseconds + batch.handoffMillis },
                )
            s.copy(
                acceptedMotion = tracks,
                appliedPace =
                    pace?.takeIf {
                        it.request === s.score &&
                            !s.edgeRequested &&
                            batch.targetRevision == s.edgeRevision &&
                            batch.handoffMillis <= end
                    },
                acceptedOrigin = origin,
                acceptedTailMillis = end,
                refillMarginMillis = margin,
                arrivals = (s.arrivals + sample).takeLast(16),
                pendingEditAt = s.pendingEditAt.takeIf { edit == null },
            )
        }
    }
}
