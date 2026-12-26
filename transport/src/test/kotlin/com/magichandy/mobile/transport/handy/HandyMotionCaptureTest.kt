package com.magichandy.mobile.transport.handy

import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DeviceStatus
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.ScanResultId
import com.magichandy.mobile.core.api.Secret
import com.magichandy.mobile.core.api.StopSource
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.core.ports.BufferedRecovery
import com.magichandy.mobile.core.ports.DeviceDirectory
import com.magichandy.mobile.core.ports.DeviceTransport
import com.magichandy.mobile.core.ports.ModelRequest
import com.magichandy.mobile.core.ports.MotionBatch
import com.magichandy.mobile.core.ports.OutputFence
import com.magichandy.mobile.core.ports.OutputSlice
import com.magichandy.mobile.core.ports.StopEvidence
import com.magichandy.mobile.core.ports.StructuredProvider
import com.magichandy.mobile.core.ports.TextMessage
import com.magichandy.mobile.core.ports.TextResult
import com.magichandy.mobile.core.ports.TimedDevice
import com.magichandy.mobile.core.ports.WriteResult
import com.magichandy.mobile.core.ports.confirmIdleForConnection
import com.magichandy.mobile.core.testing.InMemoryModels
import com.magichandy.mobile.transport.ble.BluetoothConnector
import com.magichandy.mobile.transport.simulated.DebugFixture
import java.io.File
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Public Start, chat update and emergency Stop through real encoders and inert endpoint peers. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class HandyMotionCaptureTest {
    @Test fun `cloud manual wire`() = runTest { capture("cloud", "manual") }

    @Test fun `cloud chat wire`() = runTest { capture("cloud", "chat") }

    @Test fun `bluetooth manual wire`() = runTest { capture("ble", "manual") }

    @Test fun `bluetooth chat wire`() = runTest { capture("ble", "chat") }

    @Test
    fun `Cloud arrival slack survives ordinary jitter and unverified firmware fail stops on starvation`() =
        runTest {
            for (lag in listOf(1000L, 1400L, 1800L, 2400L, 3200L)) delayedCloud(lag, false)
        }

    @Test
    fun `verified same stream recovers a single starving refill without replaying Play`() =
        runTest {
            delayedCloud(3200, true)
        }

    @Test
    fun `Stop preempts a blocked recovery clock read and a late callback cannot append or Play`() =
        runTest {
            delayedCloud(3200, true, stopWhileReading = true)
        }

    @Test
    fun `linked timed output survives a delayed Cloud refill and stops on expiry or cancellation`() =
        runTest {
            for (lag in listOf(1800L, 2400L, 3200L)) delayedCloud(lag, false, linked = true)
            delayedCloud(2400, false, linked = true, stopDuringWrite = true)
        }

    private suspend fun TestScope.delayedCloud(
        lag: Long,
        recover: Boolean,
        stopWhileReading: Boolean = false,
        linked: Boolean = false,
        stopDuringWrite: Boolean = false,
    ) {
        val trace = HandyMotionCapture { testScheduler.currentTime }
        val entered = CompletableDeferred<Unit>()
        val f =
            DebugFixture(this) { d ->
                d.copy(
                    devices =
                        object : DeviceDirectory by d.devices {
                            override suspend fun connect(
                                device: DeviceId,
                                ownerScope: CoroutineScope,
                            ): DeviceTransport {
                                if (device.value == "vibrator") {
                                    val ref = saved.single { it.ref.id == device }.ref
                                    return object : TimedDevice {
                                        override val device = ref
                                        override val interval = 100.milliseconds
                                        override val stopTimeout = 2.seconds

                                        override suspend fun stop(fence: OutputFence) =
                                            StopEvidence.Acknowledged

                                        override suspend fun output(
                                            slice: OutputSlice,
                                            fence: OutputFence,
                                        ): WriteResult {
                                            if (!fence.isCurrent()) return WriteResult.Stale
                                            trace.record("tick")
                                            return WriteResult.Accepted
                                        }
                                    }
                                }
                                val wire =
                                    trace.cloud(
                                        saved.single { it.ref.id == device }.ref,
                                        d.clock,
                                        true,
                                        recover,
                                    )
                                return object : DeviceTransport by wire {
                                    var activeAdds = 0
                                    override val bufferedRecovery =
                                        wire.bufferedRecovery?.let { source ->
                                            if (!stopWhileReading) source
                                            else
                                                object : BufferedRecovery by source {
                                                    override suspend fun playhead(
                                                        fence: OutputFence
                                                    ): Long? {
                                                        entered.complete(Unit)
                                                        kotlinx.coroutines.awaitCancellation()
                                                    }
                                                }
                                        }

                                    override suspend fun write(
                                        batch: MotionBatch,
                                        fence: OutputFence,
                                    ): WriteResult {
                                        if (!batch.isFirst && ++activeAdds == 8) {
                                            if (stopDuringWrite) entered.complete(Unit)
                                            delay(lag)
                                        }
                                        return wire.write(batch, fence)
                                    }
                                }
                            }
                        }
                )
            }
        try {
            f.onboard()
            f.send(
                UserIntent.AddCloudHandy(
                    "Cloud fixture",
                    Secret("fixtureKey"),
                    connectAfterSave = true,
                )
            )
            awaitCallback {
                f.core.state.value.devices.devices.any { it.status == DeviceStatus.Connected }
            }
            if (linked) f.connect(DeviceId("vibrator"))
            f.send(UserIntent.StartMotion)
            awaitCallback { trace.events.any { it.op == "play" } }
            if (stopWhileReading || stopDuringWrite) {
                repeat(500) {
                    if (!entered.isCompleted) {
                        advanceTimeBy(50)
                        runCurrent()
                    }
                }
                assertTrue(entered.isCompleted)
                val count = trace.events.count { it.op == "add" }
                val ticks = trace.events.count { it.op == "tick" }
                f.core.emergencyStop(StopSource.Notification)
                awaitCallback { f.core.state.value.stopReceipt?.isAllConfirmed == true }
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals(count, trace.events.count { it.op == "add" })
                assertEquals(ticks, trace.events.count { it.op == "tick" })
                assertEquals(1, trace.events.count { it.op == "play" })
                assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
                return
            }
            advanceTimeBy(25_000)
            runCurrent()
            val adds = trace.events.filter { it.op == "add" && it["margin"] != null }
            if (linked) {
                assertTrue(trace.events.any { it.op == "tick" })
                assertEquals(
                    if (lag > 2400) RunPhase.Idle else RunPhase.Playing,
                    f.core.state.value.run.phase,
                )
                if (lag > 2400) {
                    assertEquals(MotionFaultKind.Starved, f.core.state.value.lastMotionFault?.kind)
                    assertEquals(1, trace.events.count { it.op == "play" })
                    return
                }
            }
            val margin = adds[7].getValue("margin").jsonPrimitive.long
            println(
                "Simulated Cloud refill delay " +
                    lag +
                    " ms, previous accepted tail margin " +
                    margin +
                    " ms, recovery " +
                    recover
            )
            assertEquals(lag <= 2400, margin > 0, "delay=$lag margin=$margin")
            if (lag > 2400 && !recover) {
                assertEquals(MotionFaultKind.Starved, f.core.state.value.lastMotionFault?.kind)
                val fault = requireNotNull(f.core.state.value.lastMotionFault)
                assertTrue(fault.arrivals.isNotEmpty() && fault.arrivals.size <= 16)
                assertTrue(requireNotNull(fault.remainingAtStopMillis) < 0)
                assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
            } else {
                assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
                assertTrue(adds.drop(9).all { it.getValue("margin").jsonPrimitive.long > 0 })
            }
            assertEquals(1, trace.events.count { it.op == "play" })
            assertEquals(
                if (recover) 1 else 0,
                trace.events.count {
                    it.op == "read" && it["field"]?.jsonPrimitive?.content == "hsp/state"
                },
            )
            if (lag == 1800L && !recover) {
                val start = testScheduler.currentTime
                f.send(UserIntent.SetEdge(true))
                assertEquals(HoldPhase.Queued, f.core.state.value.run.hold?.phase)
                while (
                    f.core.state.value.run.hold?.phase != HoldPhase.Holding &&
                        testScheduler.currentTime - start < 12000
                ) {
                    advanceTimeBy(50)
                    runCurrent()
                }
                assertEquals(HoldPhase.Holding, f.core.state.value.run.hold?.phase)
                println(
                    "Simulated Cloud Edge acknowledged in " +
                        (testScheduler.currentTime - start) +
                        " ms, linked=" +
                        linked
                )
                f.send(UserIntent.SetEdge(false))
                advanceTimeBy(8000)
                assertEquals(RunPhase.Playing, f.core.state.value.run.phase)
                assertEquals(1, trace.events.count { it.op == "play" })
            }
            f.core.emergencyStop(StopSource.AppFooter)
            runCurrent()
            val count = trace.events.count { it.op == "add" }
            if (lag > 2400 && !recover) {
                assertEquals(null, f.core.state.value.motionFault)
                assertEquals(MotionFaultKind.Starved, f.core.state.value.lastMotionFault?.kind)
                assertTrue("Last motion fault" in f.core.diagnosticsReport().text)
            }
            advanceTimeBy(6000)
            runCurrent()
            assertEquals(count, trace.events.count { it.op == "add" })
        } finally {
            f.scope.cancel()
        }
    }

    private suspend fun TestScope.capture(route: String, scenario: String) {
        val trace = HandyMotionCapture { testScheduler.currentTime }
        val modelPeer = ScriptedSweep()
        val f =
            DebugFixture(this) { d ->
                val catalog = d.models.state.value
                val model = catalog.models.values.single()
                d.copy(
                    models =
                        InMemoryModels(
                            catalog.copy(
                                models =
                                    mapOf(
                                        model.info.id to
                                            model.copy(
                                                info =
                                                    model.info.copy(
                                                        capability = CapabilityLevel.Simple
                                                    )
                                            )
                                    )
                            )
                        ),
                    provider = { modelPeer },
                    devices =
                        object : DeviceDirectory by d.devices {
                            override suspend fun connect(
                                device: DeviceId,
                                ownerScope: CoroutineScope,
                            ): DeviceTransport {
                                val ref = saved.single { it.ref.id == device }.ref
                                return if (route == "ble")
                                    HandyBluetoothSession.connect(
                                        ref,
                                        ScanResultId("fixture"),
                                        BluetoothConnector { _, _, _ -> trace.bluetooth() },
                                        ownerScope,
                                        d.clock,
                                    )
                                else
                                    trace.cloud(ref, d.clock).also {
                                        assertEquals(
                                            StopEvidence.Acknowledged,
                                            it.confirmIdleForConnection(),
                                        )
                                    }
                            }
                        },
                )
            }
        try {
            f.onboard()
            if (route == "cloud")
                f.send(
                    UserIntent.AddCloudHandy(
                        "Cloud fixture",
                        Secret("fixtureKey"),
                        connectAfterSave = true,
                    )
                )
            else f.connect(DeviceId("handy"))
            awaitCallback {
                f.core.state.value.devices.devices.any { it.status == DeviceStatus.Connected }
            }
            trace.record("action") { put("name", "start") }
            f.send(
                if (scenario == "manual") UserIntent.StartMotion
                else UserIntent.SendMessage("Use steady full sweeps.")
            )
            awaitCallback { trace.events.any { it.op == "play" } }
            val steadyMillis = System.getenv("MAGICHANDY_WIRE_STEADY_MS")?.toLong() ?: 13250L
            require(steadyMillis >= 13250)
            val id =
                f.core.state.value.devices.devices
                    .single {
                        it.status == DeviceStatus.Playing || it.status == DeviceStatus.Connected
                    }
                    .id
            val sampledMillis = checkCommandedFrames(f, trace, id)
            advanceTimeBy(steadyMillis - sampledMillis)
            runCurrent()
            val beforeChange =
                trace.events.last { it.op == "add" }.points.last().jsonArray[0].jsonPrimitive.long
            trace.record("action") {
                put("name", "retarget")
                put("committed_tail_ms", beforeChange)
            }
            f.send(
                if (scenario == "manual") UserIntent.SetEdge(true)
                else UserIntent.SendMessage("Change to shorter strokes near the top.")
            )
            if (scenario == "chat") {
                val accepted = f.core.state.value.run
                assertEquals(25, accepted.commandedPace?.value)
                assertEquals(32, accepted.pendingPace?.value)
            }
            advanceTimeBy(7400)
            runCurrent()
            assertEquals(
                if (scenario == "manual") RunPhase.Edging else RunPhase.Playing,
                f.core.state.value.run.phase,
            )
            if (scenario == "chat") assertEquals(32, f.core.state.value.run.commandedPace?.value)
            assertEquals(null, f.core.state.value.run.pendingPace)
            val stop = testScheduler.currentTime
            trace.record("action") { put("name", "stop") }
            f.core.emergencyStop(StopSource.AppFooter)
            assertEquals(null, f.core.commandedPosition(id))
            awaitCallback { f.core.state.value.stopReceipt?.isAllConfirmed == true }
            assertEquals(null, f.core.state.value.run.pendingPace)
            val completed = trace.events.toList()
            if (route == "cloud") {
                val playAt =
                    completed.first { it.op == "play" }.getValue("at_ms").jsonPrimitive.long
                val active = completed.filter { it.op == "add" }
                val eighth = active[8]
                val previousTail = active[7].points.last().jsonArray[0].jsonPrimitive.long
                assertTrue(
                    previousTail - (eighth.getValue("at_ms").jsonPrimitive.long - playAt) > 2400,
                    "A 2.4 second refill delay must fit inside the previous accepted Cloud buffer",
                )
            }
            advanceTimeBy(6000)
            runCurrent()
            assertEquals(completed, trace.events.toList())
            checkStream(route, scenario, completed, beforeChange, stop)
            val output = System.getenv("MAGICHANDY_WIRE_CAPTURE")
            if (!output.isNullOrEmpty()) {
                val directory = File(output).also { it.mkdirs() }
                val data = buildJsonObject {
                    put("route", route)
                    put("scenario", scenario)
                    put("stop_ms", stop)
                    put("events", JsonArray(completed))
                }
                File(directory, "$route-$scenario.json").writeText(data.toString())
            }
        } finally {
            f.scope.cancel()
        }
    }

    /**
     * Sample the same window and interpolation as Live at 60 Hz against the device's decoded
     * points.
     */
    private fun TestScope.checkCommandedFrames(
        f: DebugFixture,
        trace: HandyMotionCapture,
        id: DeviceId,
    ): Long {
        val started = testScheduler.currentTime
        val play = trace.events.single { it.op == "play" }
        val origin =
            play.getValue("at_ms").jsonPrimitive.long -
                play.getValue("offset_ms").jsonPrimitive.long
        repeat(90) {
            val sampled = testScheduler.currentTime
            val window = requireNotNull(f.core.commandedPosition(id))
            val points =
                trace.events.filter { it.op == "add" }.flatMap { it.points }.map { it.jsonArray }
            repeat(8) { frame ->
                val elapsed = frame * 1000L / 60
                val streamTime = sampled - origin + elapsed
                val right = points.indexOfFirst { p -> p[0].jsonPrimitive.long >= streamTime }
                check(right >= 0)
                val b = points[right]
                val a = points[(right - 1).coerceAtLeast(0)]
                val from = a[0].jsonPrimitive.long
                val delta = b[0].jsonPrimitive.long - from
                val position =
                    a[1].jsonPrimitive.int +
                        (if (delta == 0L) 0.0
                        else
                            (b[1].jsonPrimitive.int - a[1].jsonPrimitive.int) *
                                (streamTime - from).toDouble() / delta)
                val limits = f.core.state.value.run.limits
                val expected =
                    limits.strokeLow.value +
                        (limits.strokeHigh.value - limits.strokeLow.value) * position / 100
                assertTrue(
                    kotlin.math.abs(expected - window.percentAfter(elapsed)) <= 1.0,
                    "Frame at " + streamTime + " ms diverged from the accepted device command",
                )
            }
            advanceTimeBy(8 * 1000L / 60)
            runCurrent()
        }
        return testScheduler.currentTime - started
    }

    private fun checkStream(
        route: String,
        scenario: String,
        events: List<JsonObject>,
        committed: Long,
        stop: Long,
    ) {
        val play = events.single { it.op == "play" }
        val playIndex = events.indexOf(play)
        assertEquals(1, events.count { it.op == "setup" })
        val coverage =
            events
                .take(playIndex)
                .filter { it.op == "add" }
                .last()
                .points
                .last()
                .jsonArray[0]
                .jsonPrimitive
                .long
        assertTrue(coverage >= 1500)
        val packets = events.filter { it.op == "add" }
        var nextIndex = 0
        for (packet in packets) {
            assertTrue(packet.points.size in 1..(if (route == "cloud") 100 else 20))
            assertEquals(nextIndex == 0, packet.getValue("flush").jsonPrimitive.boolean)
            nextIndex += packet.points.size
            assertEquals(nextIndex - 1, packet.getValue("tail").jsonPrimitive.int)
        }
        val points = packets.flatMap { it.points }.map { it.jsonArray }
        fun time(point: JsonArray) = point[0].jsonPrimitive.long
        fun position(point: JsonArray) = point[1].jsonPrimitive.int
        // The Original Handy's sparse fit at 25%, measured before the retarget. Desktop alpha.89
        // sends 56 over Cloud and its precise 149 over Bluetooth. Android adds sparse BLE
        // turnaround points.
        assertEquals(if (route == "ble") 83 else 56, points.count { time(it) < 12000 })
        assertTrue(
            points.zipWithNext().all { (a, b) -> time(a) < time(b) && position(a) != position(b) }
        )
        assertTrue(points.all { position(it) in 0..100 })
        assertTrue(time(points.last()) > stop - play.getValue("at_ms").jsonPrimitive.long)
        val lastSecond = points.filter { time(it) > time(points.last()) - 1000 }
        // At the normal 25% pace a half-width 10% hold reverses sooner than the outgoing stroke.
        // The fitted hold keeps a wider, centered span. The chat-authored band stays exact.
        val expected = if (scenario == "manual") 23..77 else 70..100
        assertTrue(time(lastSecond.first()) > committed)
        assertTrue(
            lastSecond.all { position(it) in expected },
            "Latest accepted positions must reflect the requested band.",
        )
        val settled = points.takeLastWhile { time(it) > time(points.last()) - 2600 }
        assertEquals(expected.first, settled.minOf(::position))
        assertEquals(expected.last, settled.maxOf(::position))
        val stopAction = events.indexOfLast { it.op == "action" }
        assertEquals(listOf("stop"), events.drop(stopAction + 1).map { it.op })
    }

    private fun TestScope.awaitCallback(ready: () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (!ready()) {
            runCurrent()
            check(start.elapsedNow() < 4.seconds) {
                "Virtual playback failed to reach the expected callback"
            }
            LockSupport.parkNanos(100_000)
        }
        runCurrent()
    }

    private val JsonObject.op
        get() = getValue("op").jsonPrimitive.content

    private val JsonObject.points
        get() = getValue("points").jsonArray

    private class ScriptedSweep : StructuredProvider {
        private var requestCount = 0

        override suspend fun complete(
            request: ModelRequest,
            preview: (String) -> Unit,
        ): TextResult {
            val text =
                if (++requestCount == 1)
                    """{"action":"start","edits":[{"geometry":"full_slider"},{"controls":{"speed_percent":25,"pace_variation_percent":0}},{"remove_layers":["pace"]}],"reply":"Full sweeps."}"""
                else
                    """{"action":"update","edits":[{"range":{"min_percent":70,"max_percent":100}},{"geometry":"full_band"},{"controls":{"speed_percent":32}}],"reply":"Shorter strokes."}"""
            return TextResult.Completed(text)
        }

        override suspend fun stream(
            messages: List<TextMessage>,
            preview: (String) -> Unit,
        ): TextResult = error("Expected structured chat")
    }
}
