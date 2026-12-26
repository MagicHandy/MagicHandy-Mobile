// Ported from internal/modes/edge.go at 1b80d72e.
package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.ReplyState
import com.magichandy.mobile.core.api.hasHoldPlanner
import com.magichandy.mobile.core.autopilot.edgePlan
import com.magichandy.mobile.core.autopilot.holdAdjustment
import com.magichandy.mobile.core.motion.MotionEngine
import com.magichandy.mobile.core.motion.ScoreRequest
import com.magichandy.mobile.core.motion.WorkKind
import com.magichandy.mobile.core.ports.Epoch
import com.magichandy.mobile.core.ports.HoldAdjustment
import com.magichandy.mobile.core.ports.PlanningProvider
import com.magichandy.mobile.core.ports.current
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.SemanticScore
import com.magichandy.mobile.core.score.TempoScore
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.atSpeed
import com.magichandy.mobile.core.score.holding
import java.io.IOException
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class EdgeControl(
    private val d: CoreDependencies,
    private val engine: MotionEngine,
    private val devices: Devices,
    private val ui: MutableStateFlow<AppState>,
) {
    val feedback = EdgeFeedback(d, engine, ui)

    private data class PendingRestore(
        val epoch: Epoch,
        val score: ScoreRequest?,
        val saved: Pair<SemanticScore, VibrationEnvelope?>,
    )

    private var returnJob: Job? = null
    private var nudgeJob: Job? = null
    private var interrupted: Pair<SemanticScore, VibrationEnvelope?>? = null
    private var restoring: PendingRestore? = null

    fun suspendReturn() {
        returnJob?.cancel()
        returnJob = null
        nudgeJob?.cancel()
        nudgeJob = null
        if (!engine.state.value.edgeRequested) interrupted = null
    }

    fun set(
        epoch: Epoch,
        on: Boolean,
        automatic: Boolean,
        source: MotionSource = MotionSource.You,
        interruptedScore: SemanticScore? = null,
        interruptedVibration: VibrationEnvelope? = null,
        changed: () -> Unit,
    ) {
        suspendReturn()
        val before = engine.state.value
        val roles = d.models.state.value
        val model = roles.models[roles.planner ?: roles.chat]
        val bounds = ui.value.run.limits
        val native = before.tempo
        val brief =
            if (!on || before.edgeRequested) null
            else if (interruptedScore != null) interruptedScore to interruptedVibration
            else restoring?.takeIf { it.epoch == epoch && it.score == before.score }?.saved
        if (brief != null) interrupted = brief
        val restored =
            if (!on && before.edgeRequested) interrupted.also { interrupted = null } else null
        val previous =
            if (native == null)
                brief?.first?.speed
                    ?: before.score?.score?.speed
                    ?: ui.value.run.commandedPace?.value
                    ?: 0
            else
                native.plan
                    .level((d.clock.elapsed() - native.since).inWholeMilliseconds)
                    .roundToInt()
        val chat = ui.value.chat.chatId
        val through = ui.value.chat.entries.lastOrNull()?.id
        val note = if (source == MotionSource.You) feedback.pending(epoch, chat) else null
        val allowed = ui.value.run.limits.topSpeed.value
        // A brief dip can already be slower than the hold pace its interrupted score would get.
        val dip =
            before.score?.score?.speed?.takeIf {
                native == null && brief != null && it < previous
            }
        val entry =
            note?.pace?.takeIf { it > 0 }?.coerceAtMost(minOf(dip ?: previous, allowed))
                ?: dip?.let { (minOf(it, allowed) * 0.4).roundToInt().coerceAtLeast(1) }
        engine.holds.setEdge(
            epoch,
            on,
            previous.takeIf { it > 0 }?.coerceAtMost(if (native == null) allowed else 100) ?: 25,
            source,
            entry,
        )
        val returning = engine.state.value
        if (!on && restored != null && returning.epoch == epoch && !returning.edgeRequested) {
            val pending = PendingRestore(epoch, returning.score, restored)
            restoring = pending
            engine.launchWork(epoch, WorkKind.Planner, d.dispatchers.session) {
                try {
                    devices.playback.applyScore(
                        epoch,
                        restored.first,
                        MotionSource.Autopilot,
                        false,
                        restored.second,
                    ) {
                        engine.state.value.let {
                            it.edgeRevision == returning.edgeRevision &&
                                !it.edgeRequested &&
                                it.score == returning.score &&
                                it.pausedPosition == null
                        }
                    }
                } finally {
                    if (restoring === pending) restoring = null
                }
            }
        }
        val revision = engine.state.value.edgeRevision
        if (
            on &&
                !before.edgeRequested &&
                engine.state.value.edgeRequested &&
                source == MotionSource.You
        )
            feedback.observed(epoch, false, revision, previous)
        changed()
        if (
            !on ||
                before.edgeRequested ||
                !automatic ||
                !engine.state.value.edgeRequested ||
                model == null ||
                previous < 1
        )
            return
        val provider = d.provider(model) as? PlanningProvider ?: return
        val limit =
            if (native != null) previous else minOf(previous, ui.value.run.limits.topSpeed.value)
        val holding = engine.state.value.hold?.holdPace?.value ?: return
        fun current(): Boolean =
            engine.state.value.let {
                it.epoch == epoch &&
                    it.journal?.runId == before.journal?.runId &&
                    it.edgeRequested &&
                    it.pausedPosition == null &&
                    it.streamGeneration == before.streamGeneration &&
                    it.edgeRevision == revision &&
                    ui.value.chat.chatId == chat &&
                    d.models.state.value.chat == roles.chat &&
                    ui.value.run.limits == bounds &&
                    d.models.state.value.let { catalog ->
                        catalog.models[catalog.planner ?: catalog.chat]
                    } == model
            }
        returnJob =
            engine.launchWork(
                epoch,
                com.magichandy.mobile.core.motion.WorkKind.Planner,
                d.dispatchers.session,
            ) {
                val plan =
                    try {
                        withTimeoutOrNull(25.seconds) {
                            withContext(d.dispatchers.io) {
                                val memory =
                                    chat
                                        ?.let {
                                            feedback.context(
                                                it,
                                                model,
                                                native != null,
                                                note?.text,
                                                through,
                                            )
                                        }
                                        .orEmpty()
                                if (!current()) return@withContext null
                                edgePlan(
                                    provider,
                                    previous,
                                    holding,
                                    limit,
                                    native != null,
                                    memory,
                                )
                            }
                        }
                    } catch (_: java.io.IOException) {
                        null
                    } ?: return@launchWork
                var remaining = plan.seconds.seconds
                engine.state.first { !current() || it.hold?.phase == HoldPhase.Holding }
                while (remaining.isPositive() && current()) {
                    ui.first { it.chat.reply !is ReplyState.Streaming }
                    val started = d.clock.elapsed()
                    withTimeoutOrNull(remaining) {
                        ui.first { it.chat.reply is ReplyState.Streaming }
                    }
                    remaining -= d.clock.elapsed() - started
                }
                if (!current()) return@launchWork
                if (native != null) {
                    engine.holds.setEdge(epoch, false)
                    if (plan.gentle)
                        devices.playback.applyTempo(
                            epoch,
                            TempoScore.steady(plan.speed),
                            0,
                            MotionSource.Autopilot,
                        )
                } else {
                    val brief = interrupted.also { interrupted = null }
                    val saved =
                        brief?.first
                            ?: before.score?.score
                            ?: LayeredScore(
                                low = 0,
                                high = 100,
                                speed = previous,
                                floor = 100,
                                ceiling = 100,
                                layers = emptyList(),
                            )
                    val score =
                        (if (plan.gentle) saved.holding(previous) else saved).atSpeed(plan.speed)
                    if (
                        !devices.playback.applyScore(
                            epoch,
                            score,
                            MotionSource.Autopilot,
                            false,
                            brief?.second,
                            admitted = ::current,
                        )
                    )
                        return@launchWork
                }
                changed()
            }
    }

    fun adjust(epoch: Epoch, gentler: Boolean): Boolean {
        val before = engine.state.value
        val hold = before.hold ?: return false
        if (
            !before.edgeRequested ||
                hold.phase != HoldPhase.Holding ||
                before.pausedPosition != null ||
                before.adjustingHold ||
                before.epoch != epoch
        )
            return false
        val chat = ui.value.chat.chatId
        val through = ui.value.chat.entries.lastOrNull()?.id
        val catalog = d.models.state.value
        val model = catalog.models[catalog.planner ?: catalog.chat] ?: return false
        val limits = ui.value.run.limits
        // Native tempo is a semantic level. The owner applies the physical cap when mapping it.
        val ceiling = if (before.tempo != null) hold.returnPace else limits.topSpeed
        if (
            model.info.capability != CapabilityLevel.Advanced ||
                !model.info.isReasoningOn ||
                !ui.value.models.hasHoldPlanner ||
                !hold.allowsAdjustment(gentler, ceiling) ||
                ui.value.run.hold?.allowsAdjustment(gentler, limits.topSpeed) != true
        )
            return false
        val provider = d.provider(model) as? PlanningProvider ?: return false
        val revision = before.edgeRevision
        val maximum = minOf(hold.returnPace.value, ceiling.value)
        fun current(): Boolean {
            val state = ui.value
            val roles = d.models.state.value
            val motion = engine.state.value
            return motion.epoch == epoch &&
                motion.edgeRevision == revision &&
                state.chat.chatId == chat &&
                state.run.limits == limits &&
                roles.chat == catalog.chat &&
                roles.models[roles.planner ?: roles.chat] == model &&
                state.models.hasHoldPlanner &&
                model.hasRoute(d.network.observe().value)
        }
        suspendReturn()
        engine.holds.nudgePending(epoch, revision, true)
        nudgeJob =
            engine.launchWork(epoch, WorkKind.Planner, d.dispatchers.session) {
                try {
                    val next =
                        withTimeoutOrNull(25.seconds) {
                            withContext(d.dispatchers.io) {
                                val memory =
                                    chat
                                        ?.let {
                                            feedback.context(
                                                it,
                                                model,
                                                before.tempo != null,
                                                null,
                                                through,
                                            )
                                        }
                                        .orEmpty()
                                if (!current()) return@withContext null
                                holdAdjustment(
                                    provider,
                                    hold.holdPace.value,
                                    maximum,
                                    gentler,
                                    memory,
                                )
                            }
                        } ?: return@launchWork
                    if (!current() || next == hold.holdPace.value) return@launchWork
                    if (engine.holds.nudge(epoch, revision, next) && chat != null)
                        feedback.applied(
                            epoch,
                            chat,
                            revision + 1,
                            HoldAdjustment(hold.holdPace.value, next, before.tempo != null),
                        )
                } catch (_: IOException) {} finally {
                    engine.holds.nudgePending(epoch, revision, false)
                }
            }
        return true
    }
}
