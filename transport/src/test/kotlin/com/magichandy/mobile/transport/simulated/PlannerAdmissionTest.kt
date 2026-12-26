package com.magichandy.mobile.transport.simulated

import com.magichandy.mobile.core.CoreDispatchers
import com.magichandy.mobile.core.api.AutopilotStatus
import com.magichandy.mobile.core.api.Banner
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.CheckIns
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DeviceLimit
import com.magichandy.mobile.core.api.DeviceSettings
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.StartRefusal
import com.magichandy.mobile.core.api.StepDirection
import com.magichandy.mobile.core.api.StopSource
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.core.ports.DeviceDirectory
import com.magichandy.mobile.core.ports.DeviceTransport
import com.magichandy.mobile.core.ports.ModelRequest
import com.magichandy.mobile.core.ports.NetworkState
import com.magichandy.mobile.core.ports.StructuredProvider
import com.magichandy.mobile.core.ports.TextResult
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
internal class PlannerAdmissionTest {
    @Test
    fun `a silent sole vibrator cannot start planning`() = runTest {
        var calls = 0
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    calls++
                    return TextResult.Interrupted
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        val id = DeviceId("vibrator")
        f.connect(id)
        repeat(10) {
            f.send(
                UserIntent.StepDeviceLimit(id, DeviceLimit.VibrationMaximum, StepDirection.Down, 2)
            )
        }
        val row = f.core.state.value.devices.devices.single { it.id == id }
        assertEquals(0, (row.settings as DeviceSettings.Vibrator).maxLevel.value)
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(1000)
        assertEquals(0, calls)
        assertEquals(AutopilotStatus.Off, f.core.state.value.autopilot.status)
        assertTrue(f.core.state.value.banners.any { it is Banner.StartRefused })
        f.scope.cancel()
    }

    @Test
    fun `invalid local geometry gets one correction with unchanged history then backs off`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return TextResult.Completed(
                            """{"edits":{"controls":{"min_percent":80,"max_percent":81}},"basis":"Narrow","reply":""}"""
                        )
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            val saved = f.d.models.state.value.models.values.single()
            f.d.models.save(
                saved.copy(info = saved.info.copy(capability = CapabilityLevel.Intermediate))
            )
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartMotion)
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(1000)
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.continuousPlan })
            assertEquals(requests.first().schema, requests.last().schema)
            assertEquals(
                requests.first().messages.dropLast(1),
                requests.last().messages.dropLast(1),
            )
            assertTrue(
                requests
                    .last()
                    .messages
                    .last()
                    .text
                    .startsWith(requests.first().messages.last().text + "\nCorrect")
            )
            advanceTimeBy(1500)
            assertEquals(4, requests.size)
            assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
            assertTrue(f.core.state.value.autopilot.retryIn != null)
            f.core.emergencyStop(StopSource.AppFooter)
            advanceTimeBy(20000)
            assertEquals(4, requests.size)
            assertNull(f.core.state.value.autopilot.retryIn)
            f.scope.cancel()
        }

    @Test
    fun `a nine second first decision gets four seconds of playback before the next change`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        if (requests.size == 1) delay(9000)
                        return TextResult.Completed(
                            """{"edits":{},"reply":"","next_check_seconds":4,"return_after_seconds":0}"""
                        )
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(9300)
            assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
            assertEquals(2, requests.size)
            advanceTimeBy(3450)
            assertEquals(2, requests.size)
            advanceTimeBy(1000)
            assertEquals(3, requests.size)
            assertTrue("recent_pace_oldest_first" in requests.last().messages.last().text)
            assertTrue("usual_window_seconds" in requests.last().messages.last().text)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `malformed local output does not trigger a semantic correction`() = runTest {
        var count = 0
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    count++
                    return TextResult.Completed("{")
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        val saved = f.d.models.state.value.models.values.single()
        f.d.models.save(saved.copy(info = saved.info.copy(capability = CapabilityLevel.Simple)))
        f.connect(DeviceId("handy"))
        f.send(UserIntent.StartMotion)
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(1000)
        assertEquals(1, count)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `a ceiling below a single motor step cannot admit a solo run`() = runTest {
        var attempts = 0
        val planner =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    attempts++
                    return TextResult.Interrupted
                }
            }
        val f =
            DebugFixture(this) { deps ->
                deps.copy(
                    provider = { planner },
                    devices =
                        object : DeviceDirectory by deps.devices {
                            override suspend fun connect(
                                device: DeviceId,
                                ownerScope: CoroutineScope,
                            ): DeviceTransport {
                                val base = checkNotNull(deps.devices.connect(device, ownerScope))
                                return object : DeviceTransport by base {
                                    override val vibrationSteps = 1
                                }
                            }
                        },
                )
            }
        f.onboard()
        f.connect(DeviceId("vibrator"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(1000)
        assertEquals(0, attempts)
        assertEquals(
            StartRefusal.VibratorBelowStep,
            f.core.state.value.banners.filterIsInstance<Banner.StartRefused>().single().cause,
        )
        f.scope.cancel()
    }

    @Test
    fun `a motor test cannot be taken over by Autopilot`() = runTest {
        var attempts = 0
        val planner =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    attempts++
                    return TextResult.Interrupted
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { planner }) }
        f.onboard()
        val id = DeviceId("vibrator")
        f.connect(id)
        f.send(UserIntent.TestMotion(id))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(100)
        assertEquals(0, attempts)
        assertEquals(
            StartRefusal.TestInProgress,
            f.core.state.value.banners.filterIsInstance<Banner.StartRefused>().single().cause,
        )
        advanceTimeBy(15000)
        assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
        f.scope.cancel()
    }

    @Test
    fun `a solo plan must choose a playable vibration before the journal starts motion`() =
        runTest {
            var attempts = 0
            val planner =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        attempts++
                        val level = if (attempts == 1) 0 else 35
                        return TextResult.Completed(
                            """{"edits":{},"reply":"","vibration":{"mode":"steady","level_percent":$level},"next_check_seconds":10}"""
                        )
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { planner }) }
            f.onboard()
            f.connect(DeviceId("vibrator"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(1000)
            assertEquals(1, attempts)
            assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
            advanceTimeBy(2000)
            assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `spoken check-ins make no provider call when a sole vibrator is muted mid-run`() = runTest {
        var speechCalls = 0
        val planner =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    if ("\"task\":\"Decide whether" in request.messages.last().text) {
                        speechCalls++
                    }
                    return TextResult.Completed(
                        """{"edits":{},"reply":"","vibration":{"mode":"steady","level_percent":40},"next_check_seconds":60}"""
                    )
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { planner }) }
        f.onboard()
        val id = DeviceId("vibrator")
        f.connect(id)
        f.send(UserIntent.SetCheckIns(CheckIns.Talk))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(1500)
        assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
        repeat(10) {
            f.send(
                UserIntent.StepDeviceLimit(id, DeviceLimit.VibrationMaximum, StepDirection.Down, 2)
            )
        }
        assertEquals(
            0,
            (f.core.state.value.devices.devices.single { it.id == id }.settings
                    as DeviceSettings.Vibrator)
                .maxLevel
                .value,
        )
        advanceTimeBy(180_000)
        assertEquals(0, speechCalls)
        assertEquals(AutopilotStatus.Paused, f.core.state.value.autopilot.status)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `pace history records accepted chat and autopilot edits across eager planning and holds`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult =
                        TextResult.Completed(
                            """{"action":"update","basis":"User asked for 40.","edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":40}}},"stay_unchanged":false,"reply":"Faster."}"""
                        )

                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return when (requests.size) {
                            1 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":30}}},"reply":"","next_check_seconds":4,"return_after_seconds":0}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":15,"return_after_seconds":0}"""
                                )
                        }
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.SetChangeFrequency(com.magichandy.mobile.core.api.ChangeFrequency(8)))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(5000)
            assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
            f.send(UserIntent.SendMessage("Go faster to 40"))
            advanceTimeBy(35_000)
            val facts = requests.last().messages.last().text
            assertTrue("recent_pace_oldest_first" in facts)
            assertTrue("\"setting\":30" in facts)
            assertTrue("\"setting\":40" in facts)
            assertTrue("\"from_chat\":true" in facts)
            assertTrue("stroke_pace_note" in facts)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `brief return_after_seconds accent returns automatically without another model call`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return when (requests.size) {
                            1 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":10,"return_after_seconds":0}"""
                                )
                            2 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"reply":"","next_check_seconds":20,"return_after_seconds":4}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                                )
                        }
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(11_500)
            assertEquals(2, requests.size)
            assertEquals(55, f.core.state.value.run.commandedPace?.value)
            advanceTimeBy(6_000)
            // Returned automatically to 25 without issuing a 3rd model request before the comeback!
            assertEquals(25, f.core.state.value.run.commandedPace?.value)
            assertTrue(requests.size >= 3)
            val thirdFacts = requests[2].messages.last().text
            assertTrue("returned after 4" in thirdFacts)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `asking chat to stay unchanged keeps a brief Autopilot change instead of returning`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult =
                        TextResult.Completed(
                            """{"action":"none","basis":"Keep exact motion.","edits":{},"stay_unchanged":true,"reply":"Keeping this exact pace."}"""
                        )

                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return when (requests.size) {
                            1 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                                )
                            2 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"reply":"","next_check_seconds":20,"return_after_seconds":5}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                                )
                        }
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(6_500)
            assertEquals(55, f.core.state.value.run.commandedPace?.value)
            f.send(UserIntent.SendMessage("Keep it right here."))
            advanceTimeBy(10_000)
            assertEquals(55, f.core.state.value.run.commandedPace?.value)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `Edge pressed during a brief change returns to the interrupted motion`() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return when (requests.size) {
                        1 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":28}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                            )
                        2 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":60}}},"reply":"","next_check_seconds":20,"return_after_seconds":8}"""
                            )
                        else ->
                            TextResult.Completed(
                                """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                            )
                    }
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(6_500)
        assertEquals(60, f.core.state.value.run.commandedPace?.value)
        f.send(UserIntent.SetEdge(true))
        advanceTimeBy(8_000)
        assertEquals(RunPhase.Edging, f.core.state.value.run.phase)
        assertEquals(28, f.core.state.value.run.hold?.returnPace?.value)
        f.send(UserIntent.SetEdge(false))
        advanceTimeBy(8_000)
        assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
        assertEquals(28, f.core.state.value.run.commandedPace?.value)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `Pause freezes a pending brief change and Stop discards it`() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return when (requests.size) {
                        1 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                            )
                        2 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"reply":"","next_check_seconds":25,"return_after_seconds":6}"""
                            )
                        else ->
                            TextResult.Completed(
                                """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                            )
                    }
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(6_000)
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        f.send(UserIntent.PauseMotion)
        advanceTimeBy(12_000)
        assertEquals(RunPhase.Paused, f.core.state.value.run.phase)
        f.send(UserIntent.ResumeMotion)
        advanceTimeBy(2_000)
        // Still on the brief accent after resuming; paused duration postponed the comeback.
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        advanceTimeBy(7_000)
        assertEquals(25, f.core.state.value.run.commandedPace?.value)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `a brief change still returns on time when the planner goes offline`() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return when (requests.size) {
                        1 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                            )
                        2 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"reply":"","next_check_seconds":25,"return_after_seconds":4}"""
                            )
                        else ->
                            TextResult.Completed(
                                """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                            )
                    }
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(6_000)
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        assertEquals(2, requests.size)
        // Drop connectivity so Autopilot becomes Held; the scheduled return needs no model.
        f.network.value = NetworkState(isOnline = false, routeGeneration = 1)
        runCurrent()
        assertEquals(AutopilotStatus.Held, f.core.state.value.autopilot.status)
        advanceTimeBy(5_000)
        assertEquals(25, f.core.state.value.run.commandedPace?.value)
        assertEquals(AutopilotStatus.Held, f.core.state.value.autopilot.status)
        assertEquals(2, requests.size)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `a revision bump while returning does not lose a pending brief comeback`() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        var holdIo = false
        val heldIo = ArrayDeque<Runnable>()
        val gatingIo =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (holdIo) heldIo.addLast(block) else base.dispatch(context, block)
                }
            }
        val lanes = CoreDispatchers(base, base, base, gatingIo, base)
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return when (requests.size) {
                        1 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                            )
                        2 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"reply":"","next_check_seconds":25,"return_after_seconds":4}"""
                            )
                        else ->
                            TextResult.Completed(
                                """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                            )
                    }
                }
            }
        val f = DebugFixture(this, lanes = lanes) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(6_000)
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        // Return for 4 s is always 4,000 ms after t=5,000 ms (at t=9,000 ms); gate IO right across
        // that instant so device writes do not time out while comeback compilation is paused.
        advanceTimeBy(2_900)
        holdIo = true
        advanceTimeBy(200)
        assertTrue(heldIo.isNotEmpty())
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        f.send(UserIntent.PauseAutopilot)
        holdIo = false
        while (heldIo.isNotEmpty()) base.dispatch(EmptyCoroutineContext, heldIo.removeFirst())
        runCurrent()
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        f.send(UserIntent.ResumeAutopilot)
        advanceTimeBy(2_000)
        assertEquals(25, f.core.state.value.run.commandedPace?.value)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `a brief vibration accent over stroke follow returns the vibrator to follow`() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return when (requests.size) {
                        1 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                            )
                        2 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"vibration":{"mode":"pulse","min_percent":10,"max_percent":90,"period_seconds":2},"reply":"","next_check_seconds":10,"return_after_seconds":4}"""
                            )
                        else ->
                            TextResult.Completed(
                                """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                            )
                    }
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.connect(DeviceId("vibrator"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(6_000)
        assertEquals(55, f.core.state.value.run.commandedPace?.value)
        advanceTimeBy(12_000)
        assertEquals(25, f.core.state.value.run.commandedPace?.value)
        assertTrue(requests.size >= 3)
        val afterReturn = requests[2].messages.joinToString("\n") { it.text }
        assertTrue("\"level_follows_handy\":true" in afterReturn, afterReturn)
        assertTrue("\"mode\":\"follow\"" in afterReturn, afterReturn)
        assertFalse("\"mode\":\"pulse\"" in afterReturn, afterReturn)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `a chat speed edit during a long Autopilot pause does not carry stale pause time into resume`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult =
                        TextResult.Completed(
                            """{"action":"update","basis":"Faster.","edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":45}}},"reply":"Faster."}"""
                        )

                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return when (requests.size) {
                            1 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                                )
                        }
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(2_000)
            assertEquals(25, f.core.state.value.run.commandedPace?.value)
            f.send(UserIntent.PauseAutopilot)
            assertEquals(AutopilotStatus.Paused, f.core.state.value.autopilot.status)
            advanceTimeBy(600_000)
            f.send(UserIntent.SendMessage("Speed up to 45."))
            advanceTimeBy(1_000)
            assertEquals(45, f.core.state.value.run.commandedPace?.value)
            f.send(UserIntent.ResumeAutopilot)
            advanceTimeBy(1_000)
            val nextIn = f.core.state.value.autopilot.nextChangeIn
            assertTrue(nextIn != null && nextIn <= 120.seconds, "Unexpected nextChangeIn=$nextIn")
            advanceTimeBy(120_000)
            assertTrue(requests.size >= 2)
            val prompt = requests[1].messages.last().text
            val age =
                Regex("\"seconds_at_current_phrase\":(-?\\d+)")
                    .find(prompt)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt()
            assertTrue(age != null && age >= 0, "Expected non-negative phrase age, got $age")
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `re-pressing Edge right after manual Return keeps the new hold and still restores the pre-brief score`() =
        runTest {
            val base = StandardTestDispatcher(testScheduler)
            var holdIo = false
            val heldIo = ArrayDeque<Runnable>()
            val gatingIo =
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        if (holdIo) heldIo.addLast(block) else base.dispatch(context, block)
                    }
                }
            val lanes = CoreDispatchers(base, base, base, gatingIo, base)
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return when (requests.size) {
                            1 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":28}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                                )
                            2 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":60}}},"reply":"","next_check_seconds":25,"return_after_seconds":8}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                                )
                        }
                    }
                }
            val f = DebugFixture(this, lanes = lanes) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(6_500)
            assertEquals(60, f.core.state.value.run.commandedPace?.value)
            f.send(UserIntent.SetEdge(true))
            advanceTimeBy(8_000)
            assertEquals(RunPhase.Edging, f.core.state.value.run.phase)
            assertEquals(28, f.core.state.value.run.hold?.returnPace?.value)
            // Freeze IO while manual Return compiles the pre-brief score, then re-press Edge.
            holdIo = true
            f.send(UserIntent.SetEdge(false))
            assertTrue(heldIo.isNotEmpty())
            f.send(UserIntent.SetEdge(true))
            holdIo = false
            while (heldIo.isNotEmpty()) base.dispatch(EmptyCoroutineContext, heldIo.removeFirst())
            advanceTimeBy(8_000)
            assertEquals(RunPhase.Edging, f.core.state.value.run.phase)
            assertEquals(28, f.core.state.value.run.hold?.returnPace?.value)
            f.send(UserIntent.SetEdge(false))
            advanceTimeBy(8_000)
            assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
            assertEquals(28, f.core.state.value.run.commandedPace?.value)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `Edge during a brief dip holds below the dip and returns to the pre-dip pace`() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return when (requests.size) {
                        1 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":50}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                            )
                        2 ->
                            TextResult.Completed(
                                """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":12}}},"reply":"","next_check_seconds":25,"return_after_seconds":8}"""
                            )
                        else ->
                            TextResult.Completed(
                                """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                            )
                    }
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(6_500)
        assertEquals(12, f.core.state.value.run.commandedPace?.value)
        f.send(UserIntent.SetEdge(true))
        advanceTimeBy(8_000)
        assertEquals(RunPhase.Edging, f.core.state.value.run.phase)
        val hold = f.core.state.value.run.hold
        assertTrue(
            hold != null && hold.holdPace.value in 1..11,
            "Expected hold below dip 12, got $hold",
        )
        assertEquals(50, hold.returnPace.value)
        f.send(UserIntent.SetEdge(false))
        advanceTimeBy(8_000)
        assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
        assertEquals(50, f.core.state.value.run.commandedPace?.value)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `Stop while a brief comeback is pending halts motion and never fires the return`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return when (requests.size) {
                            1 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":25}}},"reply":"","next_check_seconds":5,"return_after_seconds":0}"""
                                )
                            2 ->
                                TextResult.Completed(
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":55}}},"reply":"","next_check_seconds":25,"return_after_seconds":6}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":20,"return_after_seconds":0}"""
                                )
                        }
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(6_000)
            assertEquals(55, f.core.state.value.run.commandedPace?.value)
            advanceTimeBy(2_000)
            f.core.emergencyStop(StopSource.AppFooter)
            runCurrent()
            assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
            assertEquals(AutopilotStatus.Off, f.core.state.value.autopilot.status)
            advanceTimeBy(15_000)
            assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
            assertEquals(AutopilotStatus.Off, f.core.state.value.autopilot.status)
            assertEquals(0, f.devices.output.value[DeviceId("handy")]?.speed?.value)
            assertEquals(2, requests.size)
            f.scope.cancel()
        }

    @Test
    fun `a muted companion vibrator never blocks a linked Handy from starting`() = runTest {
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun complete(
                    request: ModelRequest,
                    preview: (String) -> Unit,
                ): TextResult =
                    TextResult.Completed(
                        """{"action":"start","basis":"Start Handy.","edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":30}}},"reply":"Starting."}"""
                    )
            }
        val f =
            DebugFixture(this) { deps ->
                deps.copy(
                    provider = { peer },
                    devices =
                        object : DeviceDirectory by deps.devices {
                            override suspend fun connect(
                                device: DeviceId,
                                ownerScope: CoroutineScope,
                            ): DeviceTransport {
                                val base = checkNotNull(deps.devices.connect(device, ownerScope))
                                return if (device.value == "vibrator")
                                    object : DeviceTransport by base {
                                        override val vibrationSteps = 1
                                    }
                                else base
                            }
                        },
                )
            }
        f.onboard()
        f.connect(DeviceId("handy"))
        f.connect(DeviceId("vibrator"))
        f.send(UserIntent.SendMessage("Start moving."))
        advanceTimeBy(2000)
        assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
        assertFalse(f.core.state.value.banners.any { it is Banner.StartRefused })
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }

    @Test
    fun `local Simple planner corrects rebounds that vanish at the ten-point travel floor`() =
        runTest {
            val requests = mutableListOf<ModelRequest>()
            val peer =
                object : StructuredProvider by SimulatedModelProvider() {
                    override suspend fun plan(request: ModelRequest): TextResult {
                        requests += request
                        return if (requests.size == 1)
                            TextResult.Completed(
                                """{"edits":[{"focus":{"position_percent":50,"width_percent":12,"mix_percent":50,"roam_percent":0}},{"rebounds":{"count":2,"retained_width_percent":50}}],"basis":"Tiny rebounds","reply":"Tiny rebounds."}"""
                            )
                        else TextResult.Completed("""{"edits":[],"basis":"Hold","reply":"Hold."}""")
                    }
                }
            val f = DebugFixture(this) { it.copy(provider = { peer }) }
            f.onboard()
            val saved = f.d.models.state.value.models.values.single()
            f.d.models.save(saved.copy(info = saved.info.copy(capability = CapabilityLevel.Simple)))
            f.send(UserIntent.SetMotionMode(MotionMode.Simple))
            f.connect(DeviceId("handy"))
            f.send(UserIntent.StartMotion)
            f.send(UserIntent.StartAutopilot)
            advanceTimeBy(1000)
            assertTrue(requests.size >= 2)
            assertTrue("10-point travel floor" in requests[1].messages.last().text)
            f.core.emergencyStop(StopSource.AppFooter)
            f.scope.cancel()
        }

    @Test
    fun `native tempo planning also marks requests as bounded autonomous plans`() = runTest {
        val requests = mutableListOf<ModelRequest>()
        val peer =
            object : StructuredProvider by SimulatedModelProvider() {
                override suspend fun plan(request: ModelRequest): TextResult {
                    requests += request
                    return TextResult.Completed(
                        """{"routine":{"kind":"steady","level_percent":25},"air_steps":0,"next":"normal","reply":""}"""
                    )
                }
            }
        val f = DebugFixture(this) { it.copy(provider = { peer }) }
        f.onboard()
        f.connect(DeviceId("vacuglide"))
        f.send(UserIntent.StartAutopilot)
        advanceTimeBy(1000)
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.first().continuousPlan)
        f.core.emergencyStop(StopSource.AppFooter)
        f.scope.cancel()
    }
}
