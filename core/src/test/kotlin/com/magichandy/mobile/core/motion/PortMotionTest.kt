package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.CommandedPosition
import com.magichandy.mobile.core.api.Limits
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.ports.BufferedRecovery
import com.magichandy.mobile.core.ports.Clock
import com.magichandy.mobile.core.ports.Epoch
import com.magichandy.mobile.core.ports.MotionBatch
import com.magichandy.mobile.core.ports.OutputFence
import com.magichandy.mobile.core.ports.PlaybackRejected
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

internal class PortMotionTest {
    @Test
    fun `a Cloud episode reads once and persistent repeated or implausible starvation fails closed`() =
        runTest {
            var now = 1000L
            val clock =
                object : Clock {
                    override fun elapsed() = now.milliseconds

                    override fun now() = Instant.fromEpochMilliseconds(now)
                }
            var reported: Long? = 800L
            var starved = true
            var reads = 0
            val port =
                object : BufferedRecovery {
                    override fun starved(epoch: Epoch, generation: Long, tailMillis: Long) = starved

                    override suspend fun playhead(fence: OutputFence): Long? {
                        reads++
                        return reported
                    }
                }
            val stream = PlaybackStream(Epoch(1), 3)
            val fence = OutputFence(stream.epoch, stream.generation) { true }
            var recovery = CloudStarvation(clock)
            suspend fun arrival() =
                recovery.origin(port, stream, now + 5000, Duration.ZERO, fence) {}
            assertEquals(200.milliseconds, arrival())
            arrival()
            assertEquals(1, reads)
            now += 4001
            assertEquals(
                MotionFaultKind.Starved,
                assertFailsWith<PlaybackRejected> { arrival() }.kind,
            )
            recovery = CloudStarvation(clock)
            repeat(4) {
                starved = true
                reported = now
                arrival()
                starved = false
                arrival()
                now += 500
            }
            starved = true
            assertFailsWith<PlaybackRejected> { arrival() }
            for (value in listOf(null, -1L, now + 6000)) {
                recovery = CloudStarvation(clock)
                reported = value
                assertFailsWith<PlaybackRejected> { arrival() }
            }
            now = 60_000
            reported = 1
            recovery = CloudStarvation(clock)
            assertFailsWith<PlaybackRejected> { arrival() }
        }

    @Test
    fun `a hold fitted to the outgoing full sweep reduces peak speed and reversal frequency`() {
        val original = manualSweep(0..100, 25)
        val outgoing = assertNotNull(compileLayered(original, HandyModel.Original))
        val (score, fitted) =
            assertNotNull(fitHold(original, outgoing, 10, HandyModel.Original, true))
        assertTrue(score.low > 0 && score.high < 100 && score.high - score.low > 50)
        assertTrue(fitted.reversalsPerMillis <= outgoing.reversalsPerMillis)
        assertTrue(fitted.peakTravelPerSecond < outgoing.peakTravelPerSecond)
        // Widen only as far as necessary. A coarser jump to three-quarters travel makes
        // this ordinary hold linger at its ends despite a gentler, shorter sweep being available.
        val narrower = manualSweep(score.low..(score.high - 1), 10)
        val nextNarrower = assertNotNull(compileLayered(narrower, HandyModel.Original))
        assertTrue(nextNarrower.reversalsPerMillis > outgoing.reversalsPerMillis * 1.005)
    }

    @Test
    fun `accepted orientation and travel are preserved across a refill and frozen at Pause`() {
        val stream = PlaybackStream(Epoch(1), 1)
        fun batch(first: Boolean, t: Long, reverse: Boolean, old: AcceptedMotion?): AcceptedMotion {
            val frames = listOf(MotionFrame(t, Percent(0)), MotionFrame(t + 200, Percent(100)))
            return AcceptedMotion.append(
                old,
                stream,
                Duration.ZERO,
                t.milliseconds,
                MotionBatch(
                    frames,
                    Percent(25),
                    Limits(Percent(80), Percent(10), Percent(90)),
                    first,
                ),
                reverse,
            )
        }
        val first = batch(true, 0, false, null)
        val joined = batch(false, 201, true, first)
        val window: CommandedPosition = joined.view(100.milliseconds, null)
        assertEquals(50.0, window.percentAfter(0))
        assertEquals(90.0, window.percentAfter(100))
        assertEquals(10.0, window.percentAfter(900))
        val paused = joined.view(450.milliseconds, 100.milliseconds)
        assertEquals(50.0, paused.percentAfter(10_000))
    }
}
