// Adapted from internal/motion/starvation.go at d8b484be.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.core.ports.BufferedRecovery
import com.magichandy.mobile.core.ports.Clock
import com.magichandy.mobile.core.ports.DeviceTransport
import com.magichandy.mobile.core.ports.OutputFence
import com.magichandy.mobile.core.ports.PlaybackRejected
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Per-stream bounds. A healthy append ends an episode and never resets the rolling minute. */
internal class CloudStarvation(private val clock: Clock) {
    private val episodes = ArrayDeque<Duration>()
    @Volatile
    var since: Duration? = null
        private set

    suspend fun origin(
        port: BufferedRecovery,
        stream: PlaybackStream,
        tail: Long,
        origin: Duration,
        fence: OutputFence,
        started: (Duration) -> Unit,
    ): Duration {
        val sent = clock.elapsed()
        val start = since
        if (start != null && sent - start > 4.seconds)
            throw PlaybackRejected(MotionFaultKind.Starved)
        if (!port.starved(stream.epoch, stream.generation, tail)) {
            since = null
            return origin
        }
        if (start != null) return origin
        while (episodes.isNotEmpty() && sent - episodes.first() >= 60.seconds) episodes
            .removeFirst()
        if (episodes.size >= 4) throw PlaybackRejected(MotionFaultKind.Starved)
        episodes.addLast(sent)
        since = sent
        started(sent)
        val reading =
            try {
                withTimeoutOrNull(4000) { port.playhead(fence) }
            } catch (_: IOException) {
                null
            }
        if (
            !fence.isCurrent() ||
                reading == null ||
                reading < 0 ||
                reading > tail ||
                clock.elapsed() - sent > 4.seconds ||
                ((sent - origin) - reading.milliseconds).absoluteValue > 30.seconds
        )
            throw PlaybackRejected(MotionFaultKind.Starved)
        return sent - reading.milliseconds
    }
}

/**
 * The recovery read is fenced like the append. Stop never waits for the read's mutex or timeout.
 */
internal class CloudStreamRecovery(
    private val d: CoreDependencies,
    private val engine: MotionEngine,
    private val stream: PlaybackStream,
    private val owner: DeviceTransport,
    private val port: BufferedRecovery,
) {
    private val episodes = CloudStarvation(d.clock)

    suspend fun realign(tail: Long, origin: Duration): Duration? {
        val fence =
            OutputFence(stream.epoch, stream.generation) {
                val s = engine.state.value
                s.plays(stream) && s.owners[owner.device.id] === owner
            }
        return try {
            val adjusted =
                episodes.origin(port, stream, tail, origin, fence) { since ->
                    engine.launchWork(stream.epoch, WorkKind.Output, d.dispatchers.stop) {
                        delay(4001.milliseconds)
                        if (episodes.since == since)
                            engine.stop(null, stream = stream, faultKind = MotionFaultKind.Starved)
                    }
                }
            adjusted.takeIf { fence.isCurrent() }
        } catch (failure: PlaybackRejected) {
            engine.stop(null, stream = stream, faultKind = failure.kind)
            null
        }
    }
}
