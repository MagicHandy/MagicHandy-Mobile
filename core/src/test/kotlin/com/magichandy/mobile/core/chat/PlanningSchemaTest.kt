package com.magichandy.mobile.core.chat

import com.magichandy.mobile.core.api.AppLanguage
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.ports.TextMessage
import com.magichandy.mobile.core.ports.TextRole
import com.magichandy.mobile.core.score.GestureScore
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.PhraseGroup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray

internal class PlanningSchemaTest {
    private val current =
        LayeredScore(
            speed = 40,
            downRate = 55,
            groups = listOf(PhraseGroup(5, 95, 3, 80)),
            layers = emptyList(),
        )
    private val active =
        TurnContext(
            MotionMode.Layered,
            CapabilityLevel.Advanced,
            AppLanguage.English,
            true,
            true,
            false,
            current,
            10,
            45,
        )
    private val history = listOf(TextMessage(TextRole.User, "Faster."))

    @Test
    fun `directional speed preserves the pattern and stays inside English hosted active updates`() {
        val json =
            """{"action":"update","edits":{"composition":"directional_speed","speed_percent":{"op":"set","value":45},"directional_pace":{"up_rate_percent":100,"down_rate_percent":85}},"reply":"Done."}"""
        val request = checkNotNull(ChatContract.compose(active, history, 65536))
        assertEquals(
            current.copy(speed = 45, downRate = 85),
            validateProposal(json, active, request).score,
        )
        for (change in
            listOf(
                json.replace("45", "46"),
                json.replace("set", "adjust"),
                json.replace("85}", "85},\"evolve\":true"),
            )) {
            assertFailsWith<IllegalArgumentException> { validateProposal(change, active, request) }
        }
        for (c in
            listOf(
                active.copy(local = true),
                active.copy(language = AppLanguage.Japanese),
                active.copy(autopilot = true),
                active.copy(running = false, current = null),
            )) {
            assertFalse(
                "directional_speed" in
                    checkNotNull(ChatContract.compose(c, history, 65536)).schema.toString()
            )
        }
    }

    @Test
    fun `grouped controls combine disjoint fields and equivalent endpoints once`() {
        val context =
            active.copy(
                level = CapabilityLevel.Intermediate,
                local = true,
                current = LayeredScore(),
            )
        val req =
            checkNotNull(ChatContract.compose(context, history, 32768, purpose = "plan-local"))
        val edits =
            Json.parseToJsonElement(
                """[{"controls":{"min_percent":15}},{"controls":{"speed_percent":35}},{"change_by":{"min_percent":10}}]"""
            )
        assertTrue(
            req.schema.accepts(modelObject("""{"edits":$edits,"basis":"","reply":""}"""), true)
        )
        assertEquals(LayeredScore(low = 15, speed = 35), LayeredScore().edited(edits.editGroups()))
        val full = LayeredScore(floor = 90, ceiling = 90)
        assertEquals(
            full.copy(high = 55, floor = 50, ceiling = 50),
            full.edited(modelObject("""{"change_by":{"max_percent":-40}}""")),
        )
        for (raw in
            listOf(
                """{"controls":{"min_percent":15},"change_by":{"min_percent":11}}""",
                """[{"controls":{"min_percent":15}},{"controls":{"min_percent":15}}]""",
                """{"layers":[{"axis":"pace"},{"axis":"pace"}]}""",
                """{"remove_layers":["pace"],"layers":[{"axis":"pace"}]}""",
            )) assertFailsWith<IllegalArgumentException> {
            LayeredScore().edited(Json.parseToJsonElement(raw).editGroups())
        }
    }

    @Test
    fun `Advanced timing and solo start are validated on both routes in five languages`() {
        for (locale in AppLanguage.entries.filter { it != AppLanguage.System }) for (local in
            listOf(true, false)) {
            val ctx =
                active.copy(
                    language = locale,
                    local = local,
                    current = null,
                    running = false,
                    vibrator = "/vibrator-only",
                )
            val req =
                checkNotNull(
                    ChatContract.compose(
                        ctx,
                        history,
                        65536,
                        purpose = if (local) "plan-local" else "plan",
                        timingFloor = 45,
                    )
                )
            fun accepts(seconds: Int, vibration: String) =
                req.schema.accepts(
                    modelObject(
                        """{"edits":{},"reply":"","next_check_seconds":$seconds,"vibration":$vibration}"""
                    ),
                    local,
                )
            val steady = """{"mode":"steady","level_percent":33}"""
            assertTrue(accepts(2, steady))
            assertTrue(accepts(4, steady))
            assertTrue(accepts(300, steady))
            assertFalse(accepts(1, steady))
            assertFalse(accepts(301, steady))
            assertFalse(accepts(25, "null"))
            assertFalse("return_after_seconds" in req.schema.toString())
        }
    }

    @Test
    fun `Simple local planning still fits a 16k window with grouped edits`() {
        for (locale in AppLanguage.entries.filter { it != AppLanguage.System }) {
            for (mode in listOf(MotionMode.Layered, MotionMode.Simple)) {
                val ctx =
                    active.copy(
                        mode = mode,
                        language = locale,
                        level = CapabilityLevel.Simple,
                        local = true,
                        current =
                            if (mode == MotionMode.Layered) LayeredScore() else GestureScore(),
                        autopilot = true,
                    )
                val req =
                    checkNotNull(
                        ChatContract.compose(
                            ctx,
                            listOf(TextMessage(TextRole.User, "x".repeat(500))),
                            16384,
                            purpose = "plan-local",
                        )
                    )
                if (mode == MotionMode.Layered) {
                    assertTrue(
                        req.schema.accepts(
                            modelObject(
                                """{"basis":"Hold","reply":"","edits":[{"controls":{"speed_percent":30}},{"controls":{"min_percent":12}}]}"""
                            ),
                            true,
                        )
                    )
                } else {
                    assertTrue(
                        req.schema.accepts(
                            modelObject("""{"basis":"Hold","reply":"Hold.","edits":[]}"""),
                            true,
                        )
                    )
                }
                assertTrue("current_score" in req.messages.first().text)
            }
        }
    }

    @Test
    fun `Advanced local planning requires next_check_seconds and return_after_seconds for strokers`() {
        for (mode in listOf(MotionMode.Layered, MotionMode.Simple)) {
            val ctx = active.copy(mode = mode, local = true, current = null, running = false)
            val req =
                checkNotNull(
                    ChatContract.compose(
                        ctx,
                        history,
                        65536,
                        purpose = "plan-local",
                        timingFloor = 45,
                    )
                )
            val required = req.schema.getValue("required").jsonArray
            assertTrue(JsonPrimitive("next_check_seconds") in required)
            assertTrue(JsonPrimitive("return_after_seconds") in required)
            val edits = if (mode == MotionMode.Layered) "{}" else "[]"
            assertFalse(
                req.schema.accepts(modelObject("""{"edits":$edits,"reply":"Hold."}"""), true)
            )
            assertFalse(
                req.schema.accepts(
                    modelObject("""{"edits":$edits,"reply":"Hold.","next_check_seconds":2}"""),
                    true,
                )
            )
            assertFalse(
                req.schema.accepts(
                    modelObject(
                        """{"edits":$edits,"reply":"Hold.","next_check_seconds":2,"return_after_seconds":16}"""
                    ),
                    true,
                )
            )
            assertTrue(
                req.schema.accepts(
                    modelObject(
                        """{"edits":$edits,"reply":"Hold.","next_check_seconds":2,"return_after_seconds":0}"""
                    ),
                    true,
                )
            )
            assertTrue(
                req.schema.accepts(
                    modelObject(
                        """{"edits":$edits,"reply":"Hold.","next_check_seconds":20,"return_after_seconds":5}"""
                    ),
                    true,
                )
            )
        }
    }

    @Test
    fun `editing pace variation enables centered breathing without altering legacy scores`() {
        val legacy = LayeredScore(paceVariation = 12, paceCentered = false)
        val unchanged = legacy.edited(modelObject("""{"controls":{"speed_percent":35}}"""))
        assertFalse(unchanged.paceCentered)
        val edited = legacy.edited(modelObject("""{"controls":{"pace_variation_percent":16}}"""))
        assertTrue(edited.paceCentered)
        assertEquals(16, edited.paceVariation)
    }

    @Test
    fun `geometry conflicts are rejected while independent pace edits remain allowed`() {
        for (raw in
            listOf(
                """{"geometry":"full_slider","stroke_width":{"min_percent":20,"max_percent":40}}""",
                """{"geometry":"full_band","layers":[{"axis":"range","amount_percent":50,"period_cycles":8,"phase_percent":0,"shape":"drift"}]}""",
                """{"geometry":"full_and_tip","remove_layers":["range"]}""",
                """{"geometry":"full_and_base","stroke_width":{"min_percent":20,"max_percent":50}}""",
                """{"geometry":"tip_anchor","layers":[{"axis":"center","amount_percent":40,"period_cycles":8,"phase_percent":0,"shape":"drift"}]}""",
            )) {
            assertFailsWith<IllegalArgumentException>(raw) {
                LayeredScore().edited(modelObject(raw))
            }
        }
        val valid =
            LayeredScore()
                .edited(
                    modelObject(
                        """{"geometry":"full_band","layers":[{"axis":"pace","amount_percent":12,"period_cycles":10,"phase_percent":0,"shape":"drift"}]}"""
                    )
                )
        assertEquals(valid.high - valid.low, valid.floor)
    }

    @Test
    fun `rebound travel diagnostic distinguishes vanishing rebounds from active decay`() {
        val vanished = GestureScore(width = 12, mix = 50, rebounds = 2, decay = 50)
        assertFalse(vanished.reboundsAffectTravel())
        val activeRebound = GestureScore(width = 35, mix = 50, rebounds = 2, decay = 75)
        assertTrue(activeRebound.reboundsAffectTravel())
        assertFalse(activeRebound.copy(mix = 0).reboundsAffectTravel())
        assertFalse(activeRebound.copy(rebounds = 0).reboundsAffectTravel())
    }
}
