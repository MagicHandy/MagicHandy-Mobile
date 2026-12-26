package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.fixtures.fixtureJson
import com.magichandy.mobile.core.score.GestureScore
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.PhraseGroup
import com.magichandy.mobile.core.score.SweepDirection
import com.magichandy.mobile.core.score.isEasedFrom
import com.magichandy.mobile.core.score.layeredScore
import com.magichandy.mobile.core.score.newLayeredScore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

internal class ContinuousAtlasTest {
    @TestFactory
    fun `Layered fields counted motifs and regional travel reproduce desktop wire output`() =
        listOf("field", "counted", "regional").map { id ->
            DynamicTest.dynamicTest(id) {
                val data = fixtureJson("motion/layered/$id.json").jsonObject
                val plan =
                    assertNotNull(
                        compileLayered(
                            data.getValue("score").jsonObject.layeredScore(),
                            HandyModel.Original,
                        )
                    )
                if (id == "regional") {
                    // ADR 0083: directional phrases share slowdowns only between similar-length
                    // strokes, removing the alpha.89 common-clock slowdown (66,925 ms -> 57,084 ms)
                    // while keeping the stored alpha.89 fixture immutable on disk.
                    assertEquals(57084L, plan.periodMillis)
                    assertTrue(plan.periodMillis < data.getValue("period_ms").jsonPrimitive.long)
                    val sampler = BufferedSampler(plan)
                    val frames = buildList {
                        while (sampler.nextSampleMillis < 12000) addAll(sampler.nextChunk())
                    }
                    assertTrue(frames.isNotEmpty())
                    assertTrue(frames.zipWithNext().all { (a, b) -> b.timeMillis > a.timeMillis })
                    assertTrue(frames.all { it.position.value in 10..90 })
                } else {
                    compare(data, plan)
                }
            }
        }

    @Test
    fun `ADR 0083 directional phrase fitting lets speed increases reach mixed stroke lengths`() {
        val base =
            LayeredScore(
                low = 0,
                high = 100,
                speed = 40,
                floor = 28,
                paceVariation = 0,
                upRate = 80,
                downRate = 100,
                layers = emptyList(),
                groups = listOf(PhraseGroup(72, 100, 2, 100), PhraseGroup(0, 100, 1, 100)),
            )
        val slow = assertNotNull(compileLayered(base, HandyModel.Original))
        val fast = assertNotNull(compileLayered(base.copy(speed = 74), HandyModel.Original))
        assertTrue(
            fast.fittedSpeed(HandyModel.Original) - slow.fittedSpeed(HandyModel.Original) > 10.0,
            "Expected substantial speed increase across mixed lengths, got ${slow.fittedSpeed(HandyModel.Original)} -> ${fast.fittedSpeed(HandyModel.Original)}",
        )
    }

    @Test
    fun `ADR 0083 centered pace breathing keeps average travel and obeys lowered top speed`() {
        val fresh = newLayeredScore(speed = 45, seed = 17u)
        assertTrue(fresh.paceCentered)
        assertEquals(14, fresh.paceVariation)
        val legacy = fresh.copy(paceCentered = false)
        val freshPlan = assertNotNull(compileLayered(fresh, HandyModel.Original, topSpeed = 100))
        val legacyPlan = assertNotNull(compileLayered(legacy, HandyModel.Original, topSpeed = 100))
        assertTrue(
            freshPlan.fittedSpeed(HandyModel.Original) > legacyPlan.fittedSpeed(HandyModel.Original)
        )
        val capped = assertNotNull(compileLayered(fresh, HandyModel.Original, topSpeed = 45))
        assertEquals(45, capped.paceLimit)
        assertTrue(capped.fittedSpeed(HandyModel.Original) <= 45.0)
        assertTrue(
            capped.fittedSpeed(HandyModel.Original) < freshPlan.fittedSpeed(HandyModel.Original)
        )
    }

    @Test
    fun `non-breathing plans keep paceLimit zero while centered breathing records its cap`() {
        val gesture =
            assertNotNull(
                compileScore(GestureScore(speed = 45), HandyModel.Original, topSpeed = 80)
            )
        assertEquals(0, gesture.paceLimit)
        val nonCentered =
            assertNotNull(
                compileLayered(
                    LayeredScore(speed = 45, paceCentered = false, paceVariation = 14),
                    HandyModel.Original,
                    topSpeed = 80,
                )
            )
        assertEquals(0, nonCentered.paceLimit)
        val flat =
            assertNotNull(
                compileLayered(
                    LayeredScore(speed = 45, paceCentered = true, paceVariation = 0),
                    HandyModel.Original,
                    topSpeed = 80,
                )
            )
        assertEquals(0, flat.paceLimit)
        val breathing =
            assertNotNull(
                compileLayered(
                    newLayeredScore(speed = 45, seed = 17u),
                    HandyModel.Original,
                    topSpeed = 80,
                )
            )
        assertEquals(80, breathing.paceLimit)
        val belowSpeed =
            assertNotNull(
                compileLayered(
                    newLayeredScore(speed = 45, seed = 17u),
                    HandyModel.Original,
                    topSpeed = 40,
                )
            )
        assertEquals(45, belowSpeed.paceLimit)
    }

    @Test
    fun `ADR 0083 per-stroke sparse tolerance keeps tight short strokes and sparse broad sweeps`() {
        val mixed =
            LayeredScore(
                low = 0,
                high = 100,
                speed = 50,
                floor = 12,
                paceVariation = 0,
                layers = emptyList(),
                groups = listOf(PhraseGroup(88, 100, 1, 100), PhraseGroup(0, 100, 1, 100)),
            )
        val plan = assertNotNull(compileLayered(mixed, HandyModel.Original))
        val knots = plan.knotTimes(0, plan.periodMillis).sorted()
        val tolerances = knots.zipWithNext().map { (a, b) -> plan.sparsePositionTolerance(a, b) }
        assertTrue(
            tolerances.any { it < 2.0 },
            "Short 12-pt stroke should keep tighter tolerance: $tolerances",
        )
        assertTrue(
            tolerances.any { it == 3.0 },
            "Broad 100-pt stroke should keep 3.0 tolerance: $tolerances",
        )
    }

    @Test
    fun `strokePaces and eased directional phrase detection match ADR 0083 rules`() {
        val directional =
            LayeredScore(speed = 65, upRate = 70, downRate = 100, layers = emptyList())
        val paces = strokePaces(directional, HandyModel.Original, topSpeed = 80)
        assertEquals(listOf(15, 25, 40, 60, 100), paces.map { it.lengthPercent })
        assertTrue(paces.last().effectivePercent >= paces.first().effectivePercent)
        assertTrue(directional.copy(upRate = 90).isEasedFrom(directional))
        assertTrue(directional.copy(upRate = 100, speed = 70).isEasedFrom(directional))
        assertFalse(directional.copy(upRate = 60).isEasedFrom(directional))
        assertFalse(directional.copy(upRate = 100, downRate = 70).isEasedFrom(directional))
    }

    @TestFactory
    fun `semantic gesture scores reproduce the desktop period and every wire point`() =
        fixtureJson("manifest.json")
            .jsonObject
            .getValue("cases")
            .jsonArray
            .map { it.jsonObject }
            .filter { it["role"]?.jsonPrimitive?.content == "creative-atlas" }
            .map { entry ->
                DynamicTest.dynamicTest(entry.getValue("case_id").jsonPrimitive.content) {
                    val data = fixtureJson(entry.getValue("path").jsonPrimitive.content).jsonObject
                    val model =
                        HandyModel.calibration(
                            listOf(
                                data
                                    .getValue("settings")
                                    .jsonObject
                                    .getValue("handy_model")
                                    .jsonPrimitive
                                    .content
                            )
                        )
                    val score = data.getValue("score").jsonObject
                    val plan =
                        assertNotNull(
                            if ("gesture" in score) compileGesture(gesture(score), model)
                            else {
                                val points =
                                    OriginalCreativeComparison(
                                            score.num("center_percent"),
                                            score.num("span_percent"),
                                            score.num("span_min_percent"),
                                            score
                                                .getValue("phrase_seed")
                                                .jsonPrimitive
                                                .long
                                                .toUInt(),
                                            score.num("variation_percent"),
                                        )
                                        .points()
                                compileDynamic(points, data.num("speed_percent"), model)
                            }
                        )
                    compare(data, plan)
                }
            }

    private fun gesture(score: JsonObject): GestureScore {
        val g = score.getValue("gesture").jsonObject
        fun number(key: String) = g.getValue(key).jsonPrimitive.int
        return GestureScore(
            score.num("min_percent"),
            score.num("max_percent"),
            score.num("speed_percent"),
            score.num("memory_cycles"),
            score.getValue("seed").jsonPrimitive.long.toUInt(),
            score["loop_cycles"]?.jsonPrimitive?.int ?: 64,
            number("focus_percent"),
            number("focus_width_percent"),
            number("focus_mix_percent"),
            number("focus_roam_percent"),
            SweepDirection.valueOf(
                g.getValue("faster_direction").jsonPrimitive.content.replaceFirstChar {
                    it.uppercaseChar()
                }
            ),
            number("contrast_percent"),
            number("inertia_percent"),
            number("rebound_count"),
            number("rebound_decay_percent"),
            number("variation_percent"),
        )
    }

    private fun JsonObject.num(name: String) = getValue(name).jsonPrimitive.int

    private fun compare(data: JsonObject, plan: ContinuousPlan) {
        assertEquals(data.getValue("period_ms").jsonPrimitive.long, plan.periodMillis, "period")
        val sampler = BufferedSampler(plan)
        val actual = buildList {
            while (sampler.nextSampleMillis < minOf(plan.periodMillis, 12000)) addAll(
                sampler.nextChunk()
            )
        }
        val expected = data.getValue("frames").jsonArray
        for (i in 0 until minOf(actual.size, expected.size)) {
            val point = expected[i].jsonObject
            assertEquals(
                point.getValue("time_ms").jsonPrimitive.long,
                actual[i].timeMillis,
                "frame $i time",
            )
            assertEquals(
                point.num("position_percent"),
                actual[i].position.value,
                "frame $i position",
            )
        }
        assertEquals(expected.size, actual.size, "frame count")
    }
}
