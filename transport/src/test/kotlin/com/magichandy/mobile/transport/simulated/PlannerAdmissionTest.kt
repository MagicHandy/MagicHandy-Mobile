package com.magichandy.mobile.transport.simulated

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
import com.magichandy.mobile.core.ports.StructuredProvider
import com.magichandy.mobile.core.ports.TextResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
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
                            """{"edits":{},"reply":"","next_check_seconds":4}"""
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
                                    """{"edits":{"composition":"manual","controls":{"speed_percent":{"op":"set","value":30}}},"reply":"","next_check_seconds":4}"""
                                )
                            else ->
                                TextResult.Completed(
                                    """{"edits":{},"reply":"","next_check_seconds":15}"""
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
            f.core.emergencyStop(StopSource.AppFooter)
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
