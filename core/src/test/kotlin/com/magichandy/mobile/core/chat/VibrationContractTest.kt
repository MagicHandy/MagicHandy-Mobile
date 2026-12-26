package com.magichandy.mobile.core.chat

import com.magichandy.mobile.core.api.AppLanguage
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.ports.TextMessage
import com.magichandy.mobile.core.ports.TextRole
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.VibrationAccent
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.VibrationMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class VibrationContractTest {
    @Test
    fun `compact vibration preserves null and separates silence from automatic follow`() {
        for (tier in listOf(CapabilityLevel.Simple, CapabilityLevel.Intermediate)) {
            val ctx =
                TurnContext(
                    MotionMode.Layered,
                    tier,
                    AppLanguage.English,
                    false,
                    true,
                    false,
                    LayeredScore(),
                    1,
                    100,
                    vibrator = "/vibrator",
                )
            val req =
                checkNotNull(
                    ChatContract.compose(
                        ctx,
                        listOf(TextMessage(TextRole.User, "Vibration only.")),
                        65536,
                    )
                )
            fun parsed(level: String) =
                validateProposal(
                    """{"action":"none","edits":[],"reply":"Done.","vibration_level":$level}""",
                    ctx,
                    req,
                )
            assertNull(parsed("null").vibration)
            assertEquals(VibrationMode.Off, parsed("0").vibration?.mode)
            assertEquals(0.2, parsed("25").vibration?.level(3000, 0.8))
            assertNull(parsed("25").score)
        }
    }

    @Test
    fun `all locales accept Advanced phrases and legacy forms while rejecting mixed modes`() {
        for (locale in AppLanguage.entries.filter { it != AppLanguage.System }) for (local in
            listOf(true, false)) {
            val ctx =
                TurnContext(
                    MotionMode.Layered,
                    CapabilityLevel.Advanced,
                    locale,
                    true,
                    true,
                    false,
                    LayeredScore(),
                    1,
                    100,
                    vibrator = "/vibrator",
                    local = local,
                )
            val req =
                checkNotNull(
                    ChatContract.compose(
                        ctx,
                        listOf(TextMessage(TextRole.User, "Change vibration.")),
                        65536,
                    )
                )
            fun parsed(json: String) =
                validateProposal(
                        """{"action":"none","edits":{},"reply":"Done.","vibration":$json}""",
                        ctx,
                        req,
                    )
                    .vibration
            val fields = """"min_percent":10,"max_percent":90,"period_seconds":2"""
            val phrase =
                """"beats":2,"rest_percent":50,"rise_percent":20,"accent":"build","restart":true"""
            val wave = checkNotNull(parsed("""{"mode":"wave",$fields,$phrase}"""))
            assertTrue(wave.restart)
            assertEquals(0.42, wave.level(100, 0.0), 1e-8)
            assertEquals(0.9, wave.level(600, 0.0), 1e-8)
            assertEquals(0.1, wave.level(1600, 0.0))
            assertEquals(1, parsed("""{"mode":"pulse",$fields}""")?.beats)
            assertEquals(0.4, parsed("""{"mode":"steady","level_percent":40}""")?.level(0, 0.0))
            assertFailsWith<IllegalArgumentException> {
                parsed("""{"mode":"steady",$fields,$phrase}""")
            }
            assertFailsWith<IllegalArgumentException> {
                parsed("""{"mode":"wave",$fields,$phrase}""".replace("beats\":2", "beats\":3"))
            }
            assertFailsWith<IllegalArgumentException> { parsed("""{"mode":"off",$fields}""") }
        }
    }

    @Test
    fun `compact chat never gains phrase controls in any language or route`() {
        for (locale in AppLanguage.entries.filter { it != AppLanguage.System }) for (local in
            listOf(true, false)) for (tier in
            listOf(CapabilityLevel.Simple, CapabilityLevel.Intermediate)) {
            val ctx =
                TurnContext(
                    MotionMode.Layered,
                    tier,
                    locale,
                    false,
                    true,
                    false,
                    LayeredScore(),
                    1,
                    100,
                    vibrator = "/vibrator",
                    local = local,
                )
            val req =
                checkNotNull(
                    ChatContract.compose(
                        ctx,
                        listOf(TextMessage(TextRole.User, "Vibration.")),
                        65536,
                    )
                )
            assertFalse("rest_percent" in req.schema.toString())
            assertTrue("vibration_level" in req.schema.toString())
        }
    }

    @Test
    fun `Chat start admits phrases and forbids a silent solo choice on both routes`() {
        for (local in listOf(true, false)) for (mode in
            listOf(MotionMode.Layered, MotionMode.Simple)) {
            val ctx =
                TurnContext(
                    mode,
                    CapabilityLevel.Advanced,
                    AppLanguage.English,
                    true,
                    false,
                    false,
                    null,
                    1,
                    100,
                    vibrator = "/vibrator-only",
                    local = local,
                )
            val request =
                checkNotNull(
                    ChatContract.compose(ctx, listOf(TextMessage(TextRole.User, "Start.")), 65536)
                )
            val edits = if (mode == MotionMode.Layered) "{}" else "[]"
            fun parse(pattern: String) =
                validateProposal(
                    """{"action":"start","reply":"Started.","edits":$edits,"vibration":$pattern}""",
                    ctx,
                    request,
                )
            val pulse =
                """{"mode":"pulse","min_percent":5,"max_percent":70,"period_seconds":4,"beats":3,"rest_percent":25,"rise_percent":50,"accent":"fade","restart":false}"""
            assertEquals(3, parse(pulse).vibration?.beats)
            assertFailsWith<IllegalArgumentException> { parse("null") }
            assertFailsWith<IllegalArgumentException> {
                parse("""{"mode":"steady","level_percent":0}""")
            }
            fun parseNone(pattern: String) =
                validateProposal(
                    """{"action":"none","reply":"Ok.","edits":$edits,"vibration":$pattern}""",
                    ctx,
                    request,
                )
            assertFailsWith<IllegalArgumentException> {
                parseNone("""{"mode":"steady","level_percent":0}""")
            }
            assertFailsWith<IllegalArgumentException> {
                parseNone("""{"mode":"steady","level_percent":1}""")
            }
            assertFailsWith<IllegalArgumentException> {
                parseNone("""{"mode":"wave","min_percent":0,"max_percent":1,"period_seconds":2}""")
            }
            assertEquals(
                25,
                parseNone("""{"mode":"steady","level_percent":25}""").vibration?.high,
            )
            assertNull(parseNone("null").vibration)
        }
    }

    @Test
    fun `cycle preview detects coarse motor flattening and merged multi-beat accents`() {
        val narrow = VibrationEnvelope(VibrationMode.Wave, 20, 26, 2.0)
        val (flatLevels, _) = narrow.previewCycle(steps = 10, maxPercent = 50)
        assertEquals(1, flatLevels)
        val mergedBuild =
            VibrationEnvelope(
                VibrationMode.Wave,
                10,
                30,
                4.0,
                beats = 4,
                accent = VibrationAccent.Build,
            )
        val (_, collapsed) = mergedBuild.previewCycle(steps = 10, maxPercent = 30)
        assertTrue(collapsed)
        val clearBuild =
            VibrationEnvelope(
                VibrationMode.Wave,
                10,
                100,
                4.0,
                beats = 3,
                accent = VibrationAccent.Build,
            )
        val (distinctLevels, clearMerged) = clearBuild.previewCycle(steps = 20, maxPercent = 100)
        assertTrue(distinctLevels > 3)
        assertFalse(clearMerged)
    }
}
