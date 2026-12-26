// Ported from internal/motion/{engine,content,plan}.go at 1b80d72e.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.ConnectionKind
import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.Limits
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.ports.DeviceTransport
import com.magichandy.mobile.core.ports.DiagnosticKind
import com.magichandy.mobile.core.ports.DiagnosticReporter
import com.magichandy.mobile.core.ports.LinearSampling
import com.magichandy.mobile.core.ports.MotionBatch
import com.magichandy.mobile.core.ports.WriteResult
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/** Renders a shared score for the selected owners, with a finite horizon for each motor test. */
internal class ManualPlayback(private val d: CoreDependencies, private val engine: MotionEngine) {
    private data class Playing(
        val stream: PlaybackStream,
        val initialPosition: PlaybackPosition,
        val timeline: ScoreTimeline? = null,
        val origin: Duration = Duration.ZERO,
    )

    private val playing = MutableStateFlow<Playing?>(null)

    fun position(stream: PlaybackStream): PlaybackPosition {
        val live = playing.value?.takeIf { it.stream == stream } ?: return PlaybackPosition()
        return live.timeline?.positionAt((d.clock.elapsed() - live.origin).inWholeMilliseconds)
            ?: live.initialPosition
    }

    fun play(
        stream: PlaybackStream,
        owners: List<DeviceTransport>,
        model: HandyModel,
        test: Boolean,
        position: PlaybackPosition,
        onStoppedAway: (suspend () -> Unit)?,
        commanded: (MotionBatch, ManualTarget) -> Unit,
    ) {
        if (test) scheduleMotorStop(stream)
        val initialPosition = Playing(stream, position)
        playing.value = initialPosition
        val output =
            engine.launchWork(stream.epoch, WorkKind.Output, d.dispatchers.output) {
                val initial =
                    ManualTarget.from(
                            d.settings.state.value.values.limits,
                            test,
                            engine.state.value.edgeRequested,
                        )
                        .pace
                if (initial.value == 0) engine.stop(null, stream = stream)
                else
                    send(
                        initialPosition,
                        owners,
                        ScoreTimeline(initial.value, model, position),
                        test,
                        onStoppedAway,
                        commanded,
                    )
            }
        output.invokeOnCompletion {
            playing.value?.takeIf { it.stream == stream }?.let { playing.compareAndSet(it, null) }
        }
    }

    private fun scheduleMotorStop(stream: PlaybackStream) {
        // A device can already be moving while the first write is awaiting its reply.
        engine.launchWork(stream.epoch, WorkKind.Output, d.dispatchers.stop) {
            delay(1500.milliseconds)
            engine.stop(null, stream = stream)
        }
    }

    private suspend fun send(
        initialPosition: Playing,
        owners: List<DeviceTransport>,
        timeline: ScoreTimeline,
        test: Boolean,
        onStoppedAway: (suspend () -> Unit)?,
        commanded: (MotionBatch, ManualTarget) -> Unit,
    ) {
        val stream = initialPosition.stream
        val sampler = timeline.bufferedSampler(owners.map { it.device })
        val timed =
            TimedPlayback(
                d,
                engine,
                stream,
                owners.filterIsInstance<com.magichandy.mobile.core.ports.TimedDevice>(),
                FollowTempo(timeline, timeline.maximumVelocity),
            )
        val buffered = owners.filterNot { it is com.magichandy.mobile.core.ports.TimedDevice }
        val linear =
            buffered
                .mapNotNull { it.linearSampling }
                .distinct()
                .associateWith { LinearSampler(timeline, it) }
        var previous: Limits? = null
        var previousTarget: ManualTarget? = null
        var acceptedTail = Duration.ZERO
        var origin = d.clock.elapsed()
        // Timed vibration consumes the same admitted frames. Size the lead for the
        // buffered Cloud owner, but only a solo stream can ever attempt recovery.
        val cloud =
            !test &&
                buffered.singleOrNull()?.device?.connection == ConnectionKind.HandyCloud &&
                owners.all { it === buffered.single() || it.device.family == DeviceFamily.Vibrator }
        val recovery =
            owners
                .singleOrNull()
                ?.takeIf { cloud }
                ?.let { owner ->
                    owner.bufferedRecovery?.let {
                        CloudStreamRecovery(d, engine, stream, owner, it)
                    }
                }
        val handoff = HoldHandoff(d, engine, stream, buffered)
        var wakeLateness = Duration.ZERO
        while (engine.state.value.plays(stream)) {
            // The OS can resume this coroutine after the previously accepted buffer ran dry.
            // Do not append to an expired HSP timeline or replay Play to hide an underrun.
            if (
                previous != null &&
                    buffered.any { it.bufferedTiming != null } &&
                    d.clock.elapsed() - origin >= acceptedTail
            )
                return engine.stop(null, stream = stream, faultKind = MotionFaultKind.Starved)
            val limits = d.settings.state.value.values.limits
            val selected = engine.state.value
            val target =
                try {
                    timeline.update(
                        selected,
                        limits,
                        test,
                        maxOf(
                            sampler.nextSampleMillis,
                            linear.values.maxOfOrNull { it.nextMillis } ?: 0,
                        ),
                        (d.clock.elapsed() - origin).inWholeMilliseconds,
                    )
                        ?: return engine.stop(
                            null,
                            stream = stream,
                            faultKind = MotionFaultKind.MotionRejected,
                        )
                } catch (_: HoldUnavailable) {
                    engine.holds.declineHold(stream, selected.edgeRevision)
                    continue
                }
            val batch: MotionBatch
            val linearBatches: Map<LinearSampling, MotionBatch>
            try {
                batch =
                    nextBatch(
                            sampler,
                            timeline,
                            previous == null,
                            limits,
                            target.pace,
                            test,
                            refillLead(buffered, cloud, wakeLateness),
                        )
                        .copy(
                            holdRevision =
                                selected.edgeRevision.takeIf { selected.hold != null } ?: -1,
                            handoffMillis = timeline.handoffMillis,
                            settledMillis = timeline.settledMillis,
                            mayRecoverStarvation = recovery != null && previous != null,
                            targetRevision = selected.edgeRevision,
                        )
                linearBatches = linear.mapValues { (_, fit) ->
                    batch.copy(
                        linearPoints =
                            fit.through(batch.frames.last().timeMillis, limits, finite = test)
                    )
                }
            } catch (_: IllegalArgumentException) {
                DiagnosticReporter.record(DiagnosticKind.TransportWriteFailed)
                return engine.stop(
                    null,
                    stream = stream,
                    faultKind = MotionFaultKind.MotionRejected,
                )
            }
            if (batch.isFirst && !prepare(stream, owners, batch, onStoppedAway)) return
            val linked = batch.isFirst && owners.size > 1 && buffered.any { it.linkedStart != null }
            if (
                linked &&
                    !sendToOwners(
                        stream,
                        buffered.filter { it.linkedStart != null },
                        batch.copy(deferPlay = true),
                        linearBatches = linearBatches,
                    )
            )
                return engine.stop(null, stream = stream)
            if (linked) origin = d.clock.elapsed()
            if (
                !sendToOwners(
                    stream,
                    buffered,
                    batch,
                    origin = origin.takeIf { linked },
                    linearBatches = linearBatches,
                ) || !engine.state.value.plays(stream)
            ) {
                engine.stop(null, stream = stream, faultKind = MotionFaultKind.DeliveryUncertain)
                return
            }
            if (previous == null) {
                if (!linked)
                    origin = buffered.singleOrNull()?.bufferedTiming?.startedAt ?: d.clock.elapsed()
                playing.compareAndSet(
                    initialPosition,
                    initialPosition.copy(timeline = timeline, origin = origin),
                )
            }
            val arrived = d.clock.elapsed() - origin
            if (recovery != null && !batch.isFirst) {
                val adjusted = recovery.realign(batch.frames.last().timeMillis, origin) ?: return
                if (adjusted != origin) {
                    origin = adjusted
                    playing.value
                        ?.takeIf { it.stream == stream }
                        ?.let { playing.compareAndSet(it, it.copy(origin = adjusted)) }
                }
            }
            engine.playbackEvidence.acceptedBatch(
                stream,
                buffered,
                batch,
                origin,
                if (previous == null) null else (acceptedTail - arrived).inWholeMilliseconds,
                timeline.matchedPace(selected.score),
            )
            timed.append(batch, origin)
            if (selected.hold?.phase != HoldPhase.Unavailable) handoff.accepted(batch, origin)
            if (previous != limits || previousTarget != target) commanded(batch, target)
            previousTarget = target
            previous = limits
            if (test) return
            acceptedTail = batch.frames.last().timeMillis.milliseconds
            val lead = acceptedTail - (d.clock.elapsed() - origin)
            if (lead <= 0.milliseconds) {
                engine.stop(null, stream = stream, faultKind = MotionFaultKind.Starved)
                return
            }
            val sleep =
                (lead - refillLead(buffered, cloud, wakeLateness)).coerceAtLeast(Duration.ZERO)
            val due = d.clock.elapsed() + sleep
            delay(sleep)
            wakeLateness = (d.clock.elapsed() - due).coerceIn(Duration.ZERO, 250.milliseconds)
        }
    }

    private fun refillLead(
        owners: List<DeviceTransport>,
        cloud: Boolean,
        wakeLateness: Duration,
    ): Duration {
        val trip =
            owners.mapNotNull { it.bufferedTiming?.recentCommandLatency }.maxOrNull()
                ?: Duration.ZERO
        if (cloud) return 2500.milliseconds + trip.coerceAtMost(1000.milliseconds) + wakeLateness
        return (trip + 450.milliseconds).coerceIn(1500.milliseconds, 2000.milliseconds)
    }

    private fun nextBatch(
        sampler: BufferedSampler,
        timeline: ScoreTimeline,
        first: Boolean,
        limits: Limits,
        pace: Percent,
        test: Boolean,
        lead: Duration,
    ): MotionBatch {
        val frames = buildList {
            addAll(sampler.nextChunk())
            while (first && last().timeMillis < lead.inWholeMilliseconds) addAll(
                sampler.nextChunk()
            )
        }
        // Slow strokes can have no fitted knot between zero and the test deadline.
        // Timed owners still need valid coverage right up to that deadline.
        val points =
            if (test) {
                frames.takeWhile { it.timeMillis < 1500 } +
                    MotionFrame(
                        1500,
                        Percent(timeline.sampleAt(1500).position.roundToInt().coerceIn(0, 100)),
                    )
            } else frames
        return MotionBatch(
            points,
            pace,
            limits,
            first,
        )
    }

    /** The entire roster finishes positioning before any owner can receive main motion. */
    private suspend fun prepare(
        stream: PlaybackStream,
        owners: List<DeviceTransport>,
        batch: MotionBatch,
        onStoppedAway: (suspend () -> Unit)?,
    ): Boolean {
        val results = coroutineScope {
            owners
                .filter { it.startupPosition != null }
                .map { owner ->
                    async(d.dispatchers.io) {
                        engine.prepare(stream, owner, batch, onStoppedAway != null)
                    }
                }
                .awaitAll()
        }
        if (results.all { it == StartupResult.Ready }) return true
        if (
            onStoppedAway != null &&
                results.all {
                    it == StartupResult.Ready || it == StartupResult.StoppedAway
                }
        )
            onStoppedAway()
        else engine.stop(null, stream = stream)
        return false
    }

    private suspend fun sendToOwners(
        stream: PlaybackStream,
        owners: List<DeviceTransport>,
        batch: MotionBatch,
        origin: Duration? = null,
        linearBatches: Map<LinearSampling, MotionBatch> = emptyMap(),
    ): Boolean = coroutineScope {
        owners
            .map { owner ->
                async(d.dispatchers.io) {
                    if (origin != null && owner.linkedStart != null)
                        engine.startBuffered(stream, owner, origin)
                    else
                        engine.write(
                            stream,
                            owner,
                            linearBatches[owner.linearSampling]?.copy(deferPlay = batch.deferPlay)
                                ?: batch,
                        )
                }
            }
            .awaitAll()
            .all { it == WriteResult.Accepted }
    }
}
