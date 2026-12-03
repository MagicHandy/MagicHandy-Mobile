package com.magichandy.mobile.transport.simulated

import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.StopSource
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.core.ports.ModelRequest
import com.magichandy.mobile.core.ports.StructuredProvider
import com.magichandy.mobile.core.ports.TextMessage
import com.magichandy.mobile.core.ports.TextResult
import com.magichandy.mobile.core.testing.InMemoryModels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
internal class HoldControlsPortTest {
    @Test
    fun `adjusting a manual hold before the first chat respects the pace floor without creating a transcript`() =
        checkManualFloor("handy", 1)

    @Test
    fun `native tempo stops offering Gentler at the configured motor minimum`() =
        checkManualFloor("vacuglide", 5)

    private fun checkManualFloor(device: String, minimum: Int) = runTest {
        var calls = 0
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    assertEquals("hold_adjustment", request.name)
                    assertFalse("remarks" in request.messages.last().text)
                    calls++
                    return TextResult.Completed("""{"gentler":1,"faster":25}""")
                }
            }
        val f = DebugFixture(this) { d -> d.copy(provider = { peer }) }
        try {
            f.onboard()
            val model = f.d.models.state.value.models.values.single()
            f.d.models.save(
                model.copy(info = model.info.copy(isReasoningOn = true)),
                selectForChat = true,
            )
            runCurrent()
            assertNull(f.core.state.value.chat.chatId)
            f.connect(DeviceId(device))
            f.send(UserIntent.StartMotion)
            advanceTimeBy(8_000)
            runCurrent()
            f.send(UserIntent.SetEdge(true))
            advanceTimeBy(8000)
            runCurrent()
            f.send(UserIntent.AdjustHold(true))
            advanceTimeBy(8000)
            runCurrent()
            val run = f.core.state.value.run
            val reached = assertNotNull(run.hold)
            assertEquals(minimum, reached.holdPace.value)
            assertEquals(minimum, reached.minimumPace.value)
            assertFalse(reached.allowsAdjustment(true, run.limits.topSpeed))
            f.send(UserIntent.AdjustHold(true))
            assertEquals(1, calls)
            assertTrue(f.d.chats.state.value.chats.isEmpty())
            f.core.emergencyStop(StopSource.AppFooter)
            runCurrent()
        } finally {
            f.scope.cancel()
        }
    }

    @Test
    fun `a human note changes only the next accepted hold and Pause preserves both Return destinations`() =
        runTest {
            val nudge = CompletableDeferred<TextResult>()
            var nudgeCalls = 0
            val peer =
                object : StructuredProvider {
                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult {
                        return TextResult.Completed(
                            """{"proposal":{"action":"hold_control","control":"next","note":"Use 8% next time","entry_pace_percent":8,"reply":"I’ll use that for your next hold."}}"""
                        )
                    }

                    override suspend fun plan(request: ModelRequest): TextResult {
                        assertEquals("hold_adjustment", request.name)
                        nudgeCalls++
                        return if (nudgeCalls == 1)
                            TextResult.Completed("""{"gentler":6,"faster":12}""")
                        else nudge.await()
                    }

                    override suspend fun stream(
                        messages: List<TextMessage>,
                        preview: (String) -> Unit,
                    ): TextResult = error("structured only")
                }
            val f =
                DebugFixture(this) { d ->
                    val catalog = d.models.state.value
                    d.copy(
                        provider = { peer },
                        models =
                            InMemoryModels(
                                catalog.copy(
                                    models =
                                        catalog.models.mapValues { (_, m) ->
                                            m.copy(
                                                info =
                                                    m.info.copy(
                                                        capability = CapabilityLevel.Advanced,
                                                        isReasoningOn = true,
                                                    )
                                            )
                                        }
                                )
                            ),
                    )
                }
            try {
                f.onboard()
                f.send(UserIntent.NewChat)
                f.connect(DeviceId("handy"))
                f.send(UserIntent.StartMotion)
                f.send(UserIntent.SendMessage("Use 8% next time"))
                assertEquals("Use 8% next time", f.core.state.value.chat.nextHoldNote)
                assertEquals(25, f.core.state.value.run.commandedPace?.value)
                f.send(UserIntent.SetEdge(true))
                assertEquals(HoldPhase.Queued, f.core.state.value.run.hold?.phase)
                advanceTimeBy(8_000)
                runCurrent()
                assertEquals(8, f.core.state.value.run.hold?.holdPace?.value)
                assertEquals(HoldPhase.Holding, f.core.state.value.run.hold?.phase)
                assertNull(f.core.state.value.chat.nextHoldNote)
                f.send(UserIntent.AdjustHold(true))
                advanceTimeBy(8_000)
                runCurrent()
                assertEquals(6, f.core.state.value.run.commandedPace?.value)
                val chat = assertNotNull(f.core.state.value.chat.chatId)
                assertEquals(6, f.d.chats.holdFeedback(chat).adjustments.single().to)
                f.send(UserIntent.PauseMotion)
                f.send(UserIntent.PauseMotion)
                assertEquals(RunPhase.Paused, f.core.state.value.run.phase)
                f.send(UserIntent.ResumeMotion)
                advanceTimeBy(8_000)
                runCurrent()
                assertEquals(6, f.core.state.value.run.hold?.holdPace?.value)
                assertEquals(25, f.core.state.value.run.hold?.returnPace?.value)
                f.send(UserIntent.SetEdge(false))
                advanceTimeBy(8_000)
                runCurrent()
                assertNull(f.core.state.value.run.hold)
                assertEquals(25, f.core.state.value.run.commandedPace?.value)
                f.send(UserIntent.SetEdge(true))
                advanceTimeBy(8_000)
                runCurrent()
                f.send(UserIntent.AdjustHold(false))
                assertTrue(f.core.state.value.run.adjustingHold)
                f.send(UserIntent.SendMessage("pause"))
                nudge.complete(TextResult.Completed("""{"gentler":8,"faster":14}"""))
                advanceTimeBy(8_000)
                runCurrent()
                assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
                assertNull(f.core.state.value.run.hold)
                assertEquals(1, f.d.chats.holdFeedback(chat).adjustments.size)
            } finally {
                f.scope.cancel()
            }
        }

    @Test
    fun `between message control is off by default and only an opted in capable planner can press Edge`() =
        runTest {
            var offered = false
            var choice = "edge"
            val peer =
                object : StructuredProvider {
                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult = TextResult.Interrupted

                    override suspend fun stream(
                        messages: List<TextMessage>,
                        preview: (String) -> Unit,
                    ): TextResult = TextResult.Interrupted

                    override suspend fun plan(request: ModelRequest): TextResult {
                        if (request.name == "edge_plan") return TextResult.Refused
                        offered =
                            request.schema.toString().contains("\"enum\":[\"edge\",\"pause\"]")
                        return if (offered)
                            TextResult.Completed("""{"proposal":{"hold":"$choice"}}""")
                        else TextResult.Refused
                    }
                }
            val f =
                DebugFixture(this) { d ->
                    val catalog = d.models.state.value
                    d.copy(
                        provider = { peer },
                        models =
                            InMemoryModels(
                                catalog.copy(
                                    models =
                                        catalog.models.mapValues { (_, m) ->
                                            m.copy(
                                                info =
                                                    m.info.copy(
                                                        capability = CapabilityLevel.Advanced,
                                                        isReasoningOn = true,
                                                    )
                                            )
                                        }
                                )
                            ),
                    )
                }
            try {
                f.onboard()
                f.send(UserIntent.NewChat)
                f.connect(DeviceId("handy"))
                f.send(UserIntent.StartMotion)
                f.send(UserIntent.StartAutopilot)
                advanceTimeBy(3000)
                runCurrent()
                assertFalse(offered)
                assertNull(f.core.state.value.run.hold)
                f.send(UserIntent.AllowAutomaticHolds(true))
                advanceTimeBy(40_000)
                runCurrent()
                assertTrue(offered)
                assertEquals(MotionSource.Autopilot, f.core.state.value.run.hold?.source)
                choice = "pause"
                f.send(UserIntent.SetEdge(false))
                advanceTimeBy(90_000)
                runCurrent()
                assertEquals(RunPhase.Paused, f.core.state.value.run.phase)
                assertEquals(MotionSource.Autopilot, f.core.state.value.run.pausedBy)
                advanceTimeBy(30_000)
                runCurrent()
                assertEquals(RunPhase.Paused, f.core.state.value.run.phase)
                assertTrue(
                    f.d.chats
                        .holdFeedback(assertNotNull(f.core.state.value.chat.chatId))
                        .observations
                        .isEmpty()
                )
                f.core.emergencyStop(StopSource.AppFooter)
                runCurrent()
            } finally {
                f.scope.cancel()
            }
        }
}
