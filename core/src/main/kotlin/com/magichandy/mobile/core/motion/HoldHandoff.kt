// Adapted from internal/motion/holding.go at d8b484be.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.ports.DeviceTransport
import com.magichandy.mobile.core.ports.MotionBatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** A queued HSP batch and an immediate LinearCmd have different acknowledgement boundaries. */
internal class HoldHandoff(
    private val d: CoreDependencies,
    private val engine: MotionEngine,
    private val stream: PlaybackStream,
    owners: List<DeviceTransport>,
) {
    private val buffered = owners.filter { it.linearReceipt == null }.map { it.device.id }.toSet()
    private var revision = -1L
    private var seen = 0

    init {
        for (owner in owners) owner.linearReceipt?.let { receipts ->
            engine.launchWork(stream.epoch, WorkKind.Output, d.dispatchers.output) {
                receipts.collectLatest { proof ->
                    if (
                        proof == null ||
                            proof.epoch != stream.epoch ||
                            proof.generation != stream.generation ||
                            proof.revision < 0
                    )
                        return@collectLatest
                    for ((time, settled) in
                        listOf(proof.handoffMillis to false, proof.settledMillis to true)) {
                        if (proof.end.millis < time) continue
                        waitUntil(proof.origin, time)
                        engine.holds.holdMark(
                            stream,
                            proof.revision,
                            setOf(owner.device.id),
                            settled,
                        )
                    }
                }
            }
        }
    }

    fun accepted(batch: MotionBatch, origin: Duration) {
        if (batch.holdRevision < 0 || buffered.isEmpty()) return
        if (revision != batch.holdRevision) {
            revision = batch.holdRevision
            seen = 0
        }
        for ((stage, time) in listOf(1 to batch.handoffMillis, 2 to batch.settledMillis)) {
            if (stage <= seen || batch.frames.last().timeMillis < time) continue
            seen = stage
            engine.launchWork(stream.epoch, WorkKind.Output, d.dispatchers.output) {
                waitUntil(origin, time)
                // A confirmed Cloud starvation read can move the accepted playhead back.
                val adjusted = engine.state.value.acceptedOrigin
                if (adjusted != null && adjusted > origin) waitUntil(adjusted, time)
                engine.holds.holdMark(stream, batch.holdRevision, buffered, stage == 2)
            }
        }
    }

    private suspend fun waitUntil(origin: Duration, time: Long) =
        delay((origin + time.milliseconds - d.clock.elapsed()).coerceAtLeast(Duration.ZERO))
}
