package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.ConnectionKind
import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.chat.edited
import com.magichandy.mobile.core.chat.modelObject
import com.magichandy.mobile.core.ports.DeviceRef
import com.magichandy.mobile.core.score.GestureScore
import com.magichandy.mobile.core.score.LayerAxis
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.PhraseGroup
import com.magichandy.mobile.core.score.newLayeredScore
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal class HandySamplingPolicyTest {
    private val cloud =
        DeviceRef(DeviceId("cloud"), "Fixture", DeviceFamily.Handy, ConnectionKind.HandyCloud)
    private val ble = cloud.copy(id = DeviceId("radio"), connection = ConnectionKind.Bluetooth)
    private val full =
        LayeredScore(
            0,
            100,
            25,
            100,
            100,
            anchor = 0,
            memory = 8,
            paceVariation = 0,
            drift = false,
            cycles = 6,
            layers = emptyList(),
        )

    @Test
    fun `twelve seconds of HSP positions and timestamps match the route-specific fixtures`() {
        // SHA-256 of the reviewed route output, one decimal "time,position" line per
        // point.
        fun verify(
            model: HandyModel,
            devices: List<DeviceRef>,
            score: LayeredScore?,
            wanted: Int,
            sha: String,
        ) {
            val timeline = ScoreTimeline(score?.speed ?: 10, model, PlaybackPosition())
            score?.let {
                assertTrue(timeline.install(it, assertNotNull(compileScore(it, model)), 0, 0))
            }
            val sampler = timeline.bufferedSampler(devices)
            val points = buildList {
                while (sampler.nextSampleMillis < 12000) addAll(sampler.nextChunk())
            }
                .filter { it.timeMillis < 12000 }
            assertEquals(wanted, points.size)
            val bytes =
                points
                    .joinToString("") { "${it.timeMillis},${it.position.value}\n" }
                    .encodeToByteArray()
            assertEquals(sha, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
            assertTrue(points.map { it.timeMillis }.containsAll(timeline.knotTimes(0, 12000)))
        }
        verify(
            HandyModel.Original,
            listOf(cloud),
            null,
            36,
            "8b61202436c0f15b2fd3273bdf90108ed3952e1761232a8f4d41fa0bf35d2fa3",
        )
        verify(
            HandyModel.Original,
            listOf(cloud),
            full,
            56,
            "430921598646f099b3e5bc5c07b18920cdbf7840a36f57f4242a7c73944f87bb",
        )
        // The single Original BLE route keeps sparse mid-strokes and rounds the two sides of a
        // turn.
        verify(
            HandyModel.Original,
            listOf(ble),
            null,
            51,
            "4063cb3e9bc9d28ecf5b7f49a5726282a0b2ec0def3f8c89f1d8ba95ec8da0f8",
        )
        verify(
            HandyModel.Original,
            listOf(ble),
            full,
            83,
            "56752fd7aecc2fe00210f0eb04fac388837c9c2709154005ae0d061ac73ac0c8",
        )
        verify(
            HandyModel.Original,
            listOf(cloud, ble),
            full,
            149,
            "2446f47105ea36369f9e92c540640f2fa0d6a84a8c3efb6a7d9d2a5f77c2f301",
        )
        verify(
            HandyModel.Standard,
            listOf(cloud),
            full,
            121,
            "ff800092eea93dfd6d55e97e2f6e34a94161769c16bfd9a2610be0cd9f83e2f5",
        )
        verify(
            HandyModel.Pro,
            listOf(cloud),
            full,
            131,
            "eecf94d5ac2f72e215e81a89d8f9106248a2dbbb49ee8ba863d23e506821a61d",
        )
        val compound =
            full.copy(
                speed = 100,
                floor = 28,
                groups = listOf(PhraseGroup(72, 100, 2, 25), PhraseGroup(0, 100, 1, 25)),
            )
        verify(
            HandyModel.Original,
            listOf(cloud),
            compound,
            58,
            "05e3108db21a399fb3bbdc93ad54de02deca3b4e68ef4af7fe629766bf88df7c",
        )
    }

    @Test
    fun `long Original Bluetooth replay retains every reversal with precise tip velocity and fewer points`() {
        val timeline = ScoreTimeline(25, HandyModel.Original, PlaybackPosition())
        val end = 715000L
        fun capture(devices: List<DeviceRef>): List<MotionFrame> {
            val sampler = timeline.bufferedSampler(devices)
            return buildList {
                while (sampler.nextSampleMillis < end) addAll(sampler.nextChunk())
            }
                .filter { it.timeMillis < end }
        }
        val mobile = capture(listOf(ble))
        val precise = capture(listOf(ble, cloud))
        val sparse = capture(listOf(cloud))
        fun turns(frames: List<MotionFrame>) =
            frames.windowed(3).mapNotNull { (a, b, c) ->
                val before =
                    1000.0 * (b.position.value - a.position.value) / (b.timeMillis - a.timeMillis)
                val after =
                    1000.0 * (c.position.value - b.position.value) / (c.timeMillis - b.timeMillis)
                if (before * after < 0) b.timeMillis to abs(after - before) else null
            }
        val reversals = turns(mobile)
        val reference = turns(precise)
        assertEquals(787, reversals.size)
        assertEquals(reference.map { it.first }, reversals.map { it.first })
        assertTrue(
            mobile.zipWithNext().all { (a, b) ->
                b.timeMillis > a.timeMillis && b.position != a.position
            }
        )
        val mobileVelocity = reversals.map { it.second }.sorted()[reversals.size / 2]
        val desktopVelocity = reference.map { it.second }.sorted()[reference.size / 2]
        assertEquals(desktopVelocity, mobileVelocity, 0.1)
        assertTrue(mobileVelocity in 34.0..35.0)
        assertTrue(mobile.size in sparse.size + 1..precise.size * 6 / 10)
        assertEquals(83, mobile.count { it.timeMillis < 12000 })
        assertEquals(149, precise.count { it.timeMillis < 12000 })
        assertEquals(56, sparse.count { it.timeMillis < 12000 })
    }

    @Test
    fun `a change of band inherits acceleration at both joins and uses precise fitting through the entry stroke`() {
        val t = ScoreTimeline(25, HandyModel.Original, PlaybackPosition())
        assertTrue(t.install(full, assertNotNull(compileScore(full, HandyModel.Original)), 0, 0))
        val s = t.bufferedSampler(listOf(cloud))
        s.nextChunk()
        val prefix = (0L until s.nextSampleMillis step 9).map(t::sampleAt)
        val next = full.copy(low = 25, high = 75, floor = 50, ceiling = 50, speed = 35)
        assertTrue(
            t.install(
                next,
                assertNotNull(compileScore(next, HandyModel.Original)),
                s.nextSampleMillis,
                100,
            )
        )
        assertEquals(prefix, (0L until s.nextSampleMillis step 9).map(t::sampleAt))
        val sections = requireNotNull(t.positionAt(0).frozen).sections
        val bridge = sections.single { it.path is TurnBridge }
        val after = sections.last()
        val start = bridge.start
        val end = after.start
        assertEquals(precisePositionTolerance, t.sparsePositionTolerance(start - 5, start + 5))
        assertEquals(precisePositionTolerance, t.sparsePositionTolerance(start + 1, end))
        for ((one, two) in sections.zipWithNext()) {
            val left = one.path.stateAt(two.start + one.offset)
            val right = two.path.stateAt(two.start + two.offset)
            assertEquals(left.position, right.position, 1e-6)
            assertEquals(left.velocity, right.velocity, 1e-7)
            assertEquals(left.acceleration, right.acceleration, 1e-8)
            assertTrue(abs(right.acceleration) > 1e-7)
        }
    }

    @Test
    fun `an upcoming band change preserves the ordinary samples before its first moving join`() {
        for (route in listOf(cloud, ble)) for (manual in listOf(false, true)) {
            fun timeline() =
                ScoreTimeline(25, HandyModel.Original, PlaybackPosition()).also {
                    if (!manual)
                        check(
                            it.install(
                                full,
                                requireNotNull(compileScore(full, HandyModel.Original)),
                                0,
                                0,
                            )
                        )
                }
            val motion = timeline()
            val s = motion.bufferedSampler(listOf(route))
            val control = timeline().bufferedSampler(listOf(route))
            val prefix = buildList {
                while (s.nextSampleMillis < 16000) {
                    val chunk = s.nextChunk()
                    assertEquals(chunk, control.nextChunk())
                    addAll(chunk)
                }
            }
            val cursor = s.nextSampleMillis
            val join = motion.knotTimes(cursor, cursor + 2000).min()
            if (manual) motion.manual(10, cursor, 13250, 12..87)
            else {
                val next = full.copy(low = 70, high = 100, floor = 30, ceiling = 30, speed = 32)
                assertTrue(
                    motion.install(
                        next,
                        requireNotNull(compileScore(next, HandyModel.Original)),
                        cursor,
                        13250,
                    )
                )
                assertTrue(join <= motion.handoffMillis)
            }
            val expected = control.nextChunk().takeWhile { it.timeMillis <= join }
            val future = buildList { repeat(6) { addAll(s.nextChunk()) } }
            assertEquals(
                expected,
                future.takeWhile { it.timeMillis <= join },
                "Unchanged leg on " + route.connection + ", manual=" + manual,
            )
            val packed = listOf(prefix.last()) + future
            for ((left, right) in packed.zipWithNext()) {
                assertTrue(right.timeMillis > left.timeMillis && right.position != left.position)
                for (at in left.timeMillis..right.timeMillis) {
                    val x =
                        left.position.value +
                            (right.position.value - left.position.value) *
                                (at - left.timeMillis).toDouble() /
                                (right.timeMillis - left.timeMillis)
                    val tolerance = motion.sparsePositionTolerance(at, at + 1) + .5
                    assertTrue(
                        abs(motion.sampleAt(at).position - x) <= tolerance + 1e-6,
                        "Encoded position at " + at,
                    )
                }
            }
        }
    }

    @Test
    fun `a long Pro gesture preserves its accepted turns within the physical speed limit`() {
        val model = HandyModel.Pro
        val score = GestureScore(speed = 100, focus = 100, roam = 0)
        val plan = requireNotNull(compileScore(score, model))
        val timeline = ScoreTimeline(100, model, PlaybackPosition())
        assertTrue(timeline.install(score, plan, 0, 0))
        val sampler = timeline.bufferedSampler(listOf(cloud))
        val frames = buildList {
            while (sampler.nextSampleMillis <= 120000) addAll(sampler.nextChunk())
        }
        val points = frames.associate { it.timeMillis to it.position.value }
        for (turn in timeline.knotTimes(0, 120001)) {
            assertEquals(timeline.sampleAt(turn).position.roundToInt(), points[turn])
        }
        for ((a, b) in frames.zipWithNext()) {
            val dt = b.timeMillis - a.timeMillis
            val travel = b.position.value - a.position.value
            assertTrue(
                dt > 0 && travel != 0 && 1000.0 * abs(travel) / dt <= model.travelRate(100) + 1e-7
            )
            for (at in a.timeMillis..b.timeMillis) {
                val encoded = a.position.value + travel * (at - a.timeMillis).toDouble() / dt
                assertTrue(
                    abs(timeline.sampleAt(at).position - encoded) <=
                        precisePositionTolerance + .500001
                )
            }
        }
    }

    @Test
    fun `a real reversal must obey the wire speed limit even beyond the next refill`() {
        val plan = requireNotNull(compileLayered(full, HandyModel.Pro))
        val points = listOf(CurvePoint(0, 0.0), CurvePoint(100, 12.49), CurvePoint(102, 12.51))
        fun fit(mandatory: Set<Long>, through: Long) =
            WireTiming(points, mandatory, plan, precisePositionTolerance, through).fit(points, null)
        assertEquals(points.take(2), fit(setOf(0L, 100L), 99))
        assertFailsWith<IllegalArgumentException> { fit(setOf(0L, 100L, 102L), 99) }
        assertFailsWith<IllegalArgumentException> { fit(setOf(0L, 100L), 101) }
    }

    @Test
    fun `a turn rounding up onto the first millisecond of a bounded window is retained`() {
        val plan =
            MotionPlan(
                listOf(CurvePoint(0, 0.0), CurvePoint(238, 100.0), CurvePoint(1000, 0.0)),
                25,
                HandyModel.Original,
            )
        for (t in plan.knotTimes(0, plan.periodMillis * 3)) assertTrue(
            t in plan.knotTimes(t, t + 1)
        )
    }

    @Test
    fun `unsent probes never interrupt high speed Standard drift`() {
        val model = HandyModel.Standard
        val old = LayeredScore(speed = 100, paceVariation = 12)
        val previous =
            old.copy(
                layers =
                    old.layers.map { if (it.axis == LayerAxis.Pace) it.copy(amount = 20) else it }
            )
        val cases =
            listOf(1u, 4u, 17u, 27u).map { previous.copy(seed = it) } +
                newLayeredScore(100, 731u).copy(cycles = 16)
        for (score in cases) {
            val timeline = ScoreTimeline(100, model, PlaybackPosition())
            assertTrue(timeline.install(score, assertNotNull(compileScore(score, model)), 0, 0))
            val sampler = timeline.bufferedSampler(listOf(cloud))
            val frames = buildList {
                while (sampler.nextSampleMillis <= 300000) addAll(sampler.nextChunk())
            }
            assertTrue(
                frames.map { it.timeMillis }.toSet().containsAll(timeline.knotTimes(0, 300001))
            )
            for ((a, b) in frames.zipWithNext()) {
                val dt = b.timeMillis - a.timeMillis
                val travel = b.position.value - a.position.value
                assertTrue(dt > 0 && 1000.0 * abs(travel) / dt <= model.travelRate(100) + 1e-7)
                for (at in a.timeMillis..b.timeMillis) {
                    val x = a.position.value + travel * (at - a.timeMillis).toDouble() / dt
                    assertTrue(
                        abs(timeline.sampleAt(at).position - x) <=
                            precisePositionTolerance + .500001
                    )
                }
            }
        }
    }

    @Test
    fun `the compiled full and short mix contains real full travel in both directions`() {
        for (side in listOf("tip", "base")) {
            val score = LayeredScore().edited(modelObject("""{"geometry":"full_and_$side"}"""))
            val plan = assertNotNull(compileScore(score, HandyModel.Original))
            val turns =
                plan.knotTimes(0, plan.periodMillis).sorted().map { plan.sampleAt(it).position }
            val travel = turns.zipWithNext { a, b -> b - a }
            assertTrue(travel.any { it >= 89.9 })
            assertTrue(travel.any { it <= -89.9 })
            assertTrue(travel.any { abs(it) < 30 })
            assertTrue(plan.fittedSpeed(HandyModel.Original) in 0.0..25.1)
        }
    }

    @Test
    fun `an unreachable mid-stroke handoff on the first unsent millisecond is released cleanly`() {
        val model = HandyModel.Standard
        val first =
            LayeredScore(
                low = 0,
                high = 100,
                speed = 100,
                floor = 100,
                ceiling = 100,
                layers = emptyList(),
            )
        val second =
            LayeredScore(
                low = 10,
                high = 90,
                speed = 80,
                floor = 80,
                ceiling = 80,
                layers = emptyList(),
            )
        val timeline = ScoreTimeline(100, model, PlaybackPosition())
        assertTrue(timeline.install(first, assertNotNull(compileScore(first, model)), 0, 0))
        val path =
            object : ContinuousPath by timeline {
                override fun isReleasableHandoff(timeMillis: Long): Boolean = timeMillis == 1001L

                override fun knotTimes(start: Long, end: Long): Set<Long> =
                    timeline.knotTimes(start, end) +
                        if (1001L in start until end) setOf(1001L) else emptySet()
            }
        val sampler = BufferedSampler(path, BufferedFit.Precise)
        val frames = buildList { repeat(5) { addAll(sampler.nextChunk()) } }
        assertTrue(frames.isNotEmpty())
        assertTrue(
            timeline.install(
                second,
                assertNotNull(compileScore(second, model)),
                sampler.nextSampleMillis,
                0,
            )
        )
        val after = buildList { repeat(5) { addAll(sampler.nextChunk()) } }
        for ((a, b) in (frames + after).zipWithNext()) {
            val dt = b.timeMillis - a.timeMillis
            assertTrue(
                dt > 0 &&
                    1000.0 * abs(b.position.value - a.position.value) / dt <=
                        model.travelRate(100) + 1e-7
            )
        }
    }
}
