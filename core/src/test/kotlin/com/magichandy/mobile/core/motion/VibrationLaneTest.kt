package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.VibrationMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

internal class VibrationLaneTest {
    @Test
    fun `repeating preserves phase and changing period matches the outgoing level`() {
        val wave = VibrationEnvelope(VibrationMode.Wave, 10, 90, 4.0)
        val lane = VibrationLane(wave, 0.seconds)
        assertSame(lane, lane.next(wave, 1.seconds))
        val edit = lane.next(wave.copy(periodSeconds = 2.0), 1.seconds)
        assertEquals(
            0.5,
            edit.envelope.level((1.seconds - edit.since).inWholeMilliseconds, 0.0),
            0.01,
        )
        val restart = lane.next(wave.copy(restart = true), 1.seconds)
        assertEquals(1.seconds, restart.since)
        assertSame(restart, restart.next(wave, 2.seconds))
        assertEquals(
            0.0,
            restart
                .next(VibrationEnvelope(VibrationMode.Off, 0, 0, 0.0), 2.seconds)
                .envelope
                .level(0, 1.0),
        )
    }

    @Test
    fun `positive plateaus exclude silence and the requested rest and age out`() {
        val stats = VibrationFeedback()
        val id = DeviceId("synthetic")
        repeat(4) { stats.observe(id, 20, false) }
        repeat(10) { stats.observe(id, 20, true) }
        repeat(3) { stats.observe(id, 20, false) }
        repeat(5) { stats.observe(id, 0, false) }
        assertEquals(1 to 4, stats.snapshot(id))
        repeat(80) { stats.observe(id, 0, false) }
        assertEquals(0 to 0, stats.snapshot(id))
    }

    @Test
    fun `switching from Follow matches the outgoing level within the new band`() {
        val wave = VibrationEnvelope(VibrationMode.Wave, 10, 70, 4.0)
        val start = 10.seconds
        for (level in listOf(0.0, 0.35, 0.6, 0.9)) {
            val lane = null.next(wave, start, level)
            assertEquals(
                level.coerceIn(0.1, 0.7),
                wave.level((start - lane.since).inWholeMilliseconds, 0.0),
                0.01,
            )
        }
    }
}
