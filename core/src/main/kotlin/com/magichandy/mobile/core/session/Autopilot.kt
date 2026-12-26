package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.AutopilotStatus
import com.magichandy.mobile.core.api.BackendNotice
import com.magichandy.mobile.core.api.Banner
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.CheckIns
import com.magichandy.mobile.core.api.ConnectionId
import com.magichandy.mobile.core.api.ConnectionStatus
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.PersonaRef
import com.magichandy.mobile.core.api.ProviderReplyFailure
import com.magichandy.mobile.core.api.ReplyState
import com.magichandy.mobile.core.api.StartRefusal
import com.magichandy.mobile.core.api.hasHoldPlanner
import com.magichandy.mobile.core.autopilot.Decision
import com.magichandy.mobile.core.autopilot.PlanFacts
import com.magichandy.mobile.core.autopilot.Planned
import com.magichandy.mobile.core.autopilot.Timing
import com.magichandy.mobile.core.chat.HoldDecision
import com.magichandy.mobile.core.chat.vibration
import com.magichandy.mobile.core.motion.EngineState
import com.magichandy.mobile.core.motion.MotionEngine
import com.magichandy.mobile.core.motion.WorkKind
import com.magichandy.mobile.core.motion.canEdge
import com.magichandy.mobile.core.ports.DiagnosticKind
import com.magichandy.mobile.core.ports.DiagnosticReporter
import com.magichandy.mobile.core.ports.Epoch
import com.magichandy.mobile.core.ports.PlanningProvider
import com.magichandy.mobile.core.ports.SavedModel
import com.magichandy.mobile.core.ports.activePersona
import com.magichandy.mobile.core.ports.current
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.SemanticScore
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.VibrationMode
import com.magichandy.mobile.core.score.isEasedFrom
import com.magichandy.mobile.core.score.samePhrase
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** All scheduling state belongs to the session dispatcher. Planning jobs never write transports. */
internal class Autopilot(
    private val d: CoreDependencies,
    private val engine: MotionEngine,
    private val devices: Devices,
    private val safety: RunSafety,
    private val ui: MutableStateFlow<AppState>,
) {
    private val timing = Timing()
    private val revision = MutableStateFlow(0L)
    private var worker: Job? = null
    private var owner: Epoch? = null

    private data class HeldFailure(val model: SavedModel, val reason: ProviderReplyFailure)

    private data class Comeback(
        var at: Duration,
        val score: SemanticScore,
        val vibration: VibrationEnvelope?,
        var phraseSince: Duration,
    )

    private var heldFailure: HeldFailure? = null
    private var paused = false
    private var standing = false
    val isStanding
        get() = standing

    private var origin = Duration.ZERO
    private var lastChange = Duration.ZERO
    private var nextChangeAt = Duration.ZERO
    private var pausedAt: Duration? = null
    private var comeback: Comeback? = null
    private var holds = 0
    private val speeds = ArrayDeque<Int>()
    private val recentChecks = ArrayDeque<Pair<Int, Int>>()
    private val paceHistory = PaceHistory()
    private val turns = AutopilotTurns(d, engine, devices, ui)
    private val edge = EdgeControl(d, engine, devices, ui)

    fun edge(epoch: Epoch, on: Boolean) {
        val interrupted = if (on) comeback.also { comeback = null } else null
        edge.set(
            epoch,
            on,
            owner == epoch && !paused,
            interruptedScore = interrupted?.score,
            interruptedVibration = interrupted?.vibration,
        ) {
            revision.value++
        }
    }

    fun adjust(epoch: Epoch, gentler: Boolean) = edge.adjust(epoch, gentler)

    fun clearNote() = edge.feedback.clear()

    fun chatChanged() {
        edge.feedback.chatChanged()
        refresh()
    }

    fun pauseObserved(epoch: Epoch) {
        val s = engine.state.value
        if (s.epoch == epoch && s.pausedPosition != null)
            edge.feedback.observed(
                epoch,
                true,
                s.edgeRevision,
                ui.value.run.commandedPace?.value ?: 0,
            )
    }

    fun chatActivity() {
        if (
            ui.value.chat.reply is ReplyState.Interrupted ||
                !engine.state.value.edgeRequested ||
                d.models.state.value.let {
                    it.models[it.chat]?.info?.let { info ->
                        info.capability == CapabilityLevel.Advanced && info.isReasoningOn
                    }
                } != true
        )
            edge.suspendReturn()
        revision.value++
    }

    suspend fun chatControl(epoch: Epoch, action: HoldDecision, message: String): Boolean {
        val s = engine.state.value
        if (s.epoch != epoch || s.members.isEmpty()) return false
        when (action.control) {
            "edge" -> {
                if (s.pausedPosition != null || s.edgeRequested) return false
                val interrupted = comeback.also { comeback = null }
                edge.set(
                    epoch,
                    true,
                    owner == epoch && !paused,
                    MotionSource.Chat,
                    interruptedScore = interrupted?.score,
                    interruptedVibration = interrupted?.vibration,
                ) {
                    revision.value++
                }
            }
            "pause" -> {
                if (s.pausedPosition == null) devices.playback.pause(epoch, MotionSource.Chat)
                refresh()
            }
            "return" -> {
                if (s.pausedPosition != null || !s.edgeRequested) return false
                edge(epoch, false)
            }
            "keep" -> Unit
            "clarify" -> edge.suspendReturn()
            "gentler",
            "faster" -> {
                if (s.hold?.phase != HoldPhase.Holding) return false
                return adjust(epoch, action.control == "gentler")
            }
            "next" -> {
                val chat = ui.value.chat.chatId ?: return false
                val roles = d.models.state.value
                if (
                    (roles.planner ?: roles.chat) != roles.chat ||
                        action.note.isBlank() ||
                        !message.contains(action.note)
                )
                    return false
                edge.feedback.note(epoch, chat, action.note, action.entryPace)
            }
            else -> return false
        }
        return true
    }

    fun refresh() {
        edge.suspendReturn()
        revision.value++
    }

    fun standingHold(value: Boolean) {
        if (value) comeback = null
        if (standing != value) {
            standing = value
            refresh()
        }
    }

    suspend fun start(epoch: Epoch) {
        if (
            worker?.isActive == true ||
                epoch != engine.epoch ||
                !ui.value.firstRun.hasAcknowledgedAdultsOnly ||
                isMotionOff()
        )
            return
        if (engine.state.value.pausedPosition != null) return
        devices.playback.startRefusal()?.let {
            devices.refused(it)
            return
        }
        if (model() == null) {
            ui.update { it.copy(backendNotice = BackendNotice.FeatureUnavailable) }
            return
        }
        val running =
            try {
                d.runHost.ensureRunning()
            } catch (_: IOException) {
                DiagnosticReporter.record(DiagnosticKind.ServiceUnavailable)
                false
            }
        if (!running) {
            devices.refused(StartRefusal.ServiceUnavailable)
            return
        }
        if (epoch != engine.epoch || isMotionOff() || !safety.autopilot(epoch, true)) return
        if (epoch != engine.epoch || isMotionOff()) {
            safety.autopilot(epoch, false)
            return
        }
        owner = epoch
        paused = false
        standing = false
        origin = d.clock.elapsed()
        lastChange = origin
        nextChangeAt = origin
        pausedAt = null
        comeback = null
        holds = 0
        speeds.clear()
        recentChecks.clear()
        paceHistory.clear()
        val launched =
            engine.launchWork(epoch, WorkKind.Planner, d.dispatchers.session) {
                revision.collectLatest { serial ->
                    val held = heldFailure?.takeIf { it.model == model() }
                    heldFailure = held
                    when {
                        owner != epoch || engine.epoch != epoch || isMotionOff() -> {
                            reset()
                            cancel()
                        }
                        paused || engine.state.value.pausedPosition != null -> {
                            if (pausedAt == null) pausedAt = d.clock.elapsed()
                            status(AutopilotStatus.Paused)
                        }
                        held != null || !reachable() -> {
                            status(AutopilotStatus.Held, held?.reason)
                            thawPause()
                            returnWhileHeld(epoch, serial)
                        }
                        engine.state.value.edgeRequested ||
                            ui.value.chat.reply is ReplyState.Streaming ->
                            status(AutopilotStatus.Active)
                        else -> {
                            thawPause()
                            drive(epoch, serial)
                        }
                    }
                }
            }
        if (!launched.isActive) {
            reset()
            return
        }
        worker = launched
    }

    fun pause(on: Boolean) {
        if (owner == null) return
        paused = on
        if (!on) heldFailure = null
        refresh()
    }

    suspend fun off() {
        val epoch = owner ?: return
        reset()
        safety.autopilot(epoch, false)
    }

    fun observeEngine(state: EngineState) {
        if (owner != null && state.epoch == owner) {
            paceHistory.observe(state, ui.value.run.limits.topSpeed.value, d.clock.elapsed())
        }
    }

    fun epochChanged(epoch: Epoch) {
        edge.feedback.chatChanged()
        if (owner != null && owner != epoch) reset()
    }

    private fun thawPause() {
        val started = pausedAt ?: return
        pausedAt = null
        val frozen = (d.clock.elapsed() - started).coerceAtLeast(Duration.ZERO)
        if (frozen > Duration.ZERO) {
            nextChangeAt += frozen
            lastChange += frozen
            comeback?.let {
                it.at += frozen
                it.phraseSince += frozen
            }
        }
    }

    private fun reset() {
        edge.suspendReturn()
        owner = null
        worker?.cancel()
        worker = null
        heldFailure = null
        paused = false
        pausedAt = null
        comeback = null
        standing = false
        recentChecks.clear()
        status(AutopilotStatus.Off)
    }

    private fun holdFailure(failure: ProviderReplyFailure?, requested: SavedModel?): Boolean {
        if (failure == null || !failure.needsFix || requested == null || requested != model())
            return false
        heldFailure = HeldFailure(requested, failure)
        status(AutopilotStatus.Held, failure)
        refresh()
        return true
    }

    /** A successful sign-in can replace a credential without changing its catalog row. */
    fun signedIn(id: ConnectionId) {
        if (heldFailure?.model?.info?.id != id) return
        heldFailure = null
        refresh()
    }

    private fun status(value: AutopilotStatus, failure: ProviderReplyFailure? = null) {
        ui.update { s ->
            val banners =
                s.banners.filterNot { it == Banner.PlanningHeld || it is Banner.PlanningFailed }
            val held =
                when {
                    value != AutopilotStatus.Held -> null
                    failure != null -> Banner.PlanningFailed(failure)
                    else -> Banner.PlanningHeld
                }
            s.copy(
                autopilot =
                    s.autopilot.copy(
                        status = value,
                        nextChangeIn = null,
                        retryIn = null,
                        finishTarget =
                            s.autopilot.finishTarget?.copy(
                                remaining =
                                    if (value == AutopilotStatus.Off) null
                                    else s.autopilot.finishTarget.remaining
                            ),
                    ),
                run = s.run.copy(isPlanningHeld = value == AutopilotStatus.Held),
                banners = listOfNotNull(held) + banners,
            )
        }
    }

    private fun model(): SavedModel? = d.models.state.value.let { it.models[it.planner ?: it.chat] }

    private fun reachable(): Boolean {
        val m = model() ?: return false
        val network = d.network.observe().value
        return m.info.status == ConnectionStatus.Ready && m.hasRoute(network)
    }

    /** Give an accepted chat target a phrase of its own before applying an automatic change. */
    fun chatChangedMotion(previous: SemanticScore? = null, next: SemanticScore? = null) {
        if (owner == null) return
        comeback = null
        val now = d.clock.elapsed()
        if (pausedAt != null) {
            // Settle prior pause time so Resume never shifts this new phrase by time before it
            // began.
            thawPause()
            pausedAt = now
        }
        val eased = previous is LayeredScore && next is LayeredScore && next.isEasedFrom(previous)
        if (!eased) lastChange = now
        holds = 0
        nextChangeAt = now + timing.motion(ui.value.autopilot.changeFrequency, "normal", null)
        refresh()
    }

    private fun isMotionOff(): Boolean =
        ui.value.settings.motionMode == MotionMode.Off ||
            d.settings.state.value.values.mode == MotionMode.Off

    private fun current(epoch: Epoch, serial: Long) =
        owner == epoch &&
            worker?.isActive == true &&
            engine.epoch == epoch &&
            revision.value == serial &&
            !paused &&
            !isMotionOff() &&
            engine.state.value.pausedPosition == null

    private suspend fun drive(epoch: Epoch, serial: Long) = coroutineScope {
        status(AutopilotStatus.Active)
        val speech =
            if (ui.value.autopilot.checkIns != CheckIns.Off) launch { speak(epoch, serial) }
            else null
        try {
            var retryDelay = 2.seconds
            while (current(epoch, serial)) {
                if (standing) {
                    awaitCancellation()
                }
                val pendingReturn = comeback
                if (pendingReturn != null) {
                    val wait = launch { countdown(epoch, nextChangeAt, stopAt = pendingReturn.at) }
                    wait.join()
                    finishComeback(epoch, serial, pendingReturn)
                    continue
                }
                val deadline = nextChangeAt
                val clock = launch { countdown(epoch, deadline) }
                val before = engine.state.value
                val requestedModel = model()
                // Membership switches from NextRun to InRun asynchronously after start.
                // For active playback the engine already owns the authoritative roster.
                val selectedDevices =
                    if (before.members.isEmpty())
                        ui.value.devices.devices.map { it.id to it.membership }
                    else null
                val blocked = devices.playback.startRefusal()
                if (blocked != null) {
                    clock.cancel()
                    devices.refused(blocked)
                    pause(true)
                    break
                }
                val planned = decision("plan")
                if (!current(epoch, serial) || model() != requestedModel) {
                    clock.cancel()
                    break
                }
                val step = (planned as? Planned.Step)?.decision
                if (step == null) {
                    clock.cancel()
                    val failure = (planned as? Planned.Failed)?.failure
                    if (holdFailure(failure, requestedModel)) break
                    status(
                        AutopilotStatus.Held,
                        failure?.takeIf { it.reason == ProviderReplyFailure.Reason.RateLimited },
                    )
                    retry(retryDelay, planned == Planned.Invalid && retryDelay > 2.seconds)
                    retryDelay = minOf(30.seconds, retryDelay * 2)
                    continue
                }
                if (ui.value.autopilot.status == AutopilotStatus.Held)
                    status(AutopilotStatus.Active)
                clock.join()
                if (!current(epoch, serial) || model() != requestedModel) break
                if (
                    !before.sameMotion(engine.state.value) ||
                        selectedDevices != null &&
                            selectedDevices !=
                                ui.value.devices.devices.map { it.id to it.membership }
                )
                    continue
                val blockedAtApply = devices.playback.startRefusal()
                if (blockedAtApply != null) {
                    devices.refused(blockedAtApply)
                    pause(true)
                    break
                }
                val briefCandidate = comebackCandidate(step)
                if (!apply(epoch, serial, step)) {
                    if (step.holdControl != null && current(epoch, serial)) {
                        status(AutopilotStatus.Held)
                        retry(retryDelay, true)
                        retryDelay = minOf(30.seconds, retryDelay * 2)
                        continue
                    }
                    if (current(epoch, serial)) {
                        devices.playback.startRefusal()?.let(devices::refused)
                        pause(true)
                    }
                    break
                }
                retryDelay = 2.seconds
                val advanced =
                    requestedModel?.info?.capability == CapabilityLevel.Advanced &&
                        ui.value.settings.motionMode != MotionMode.Tempo
                val now = d.clock.elapsed()
                var stretch =
                    timing.motion(
                        ui.value.autopilot.changeFrequency,
                        step.next,
                        step.seconds,
                        advanced,
                    )
                if (briefCandidate != null && step.returnAfter != null) {
                    val brief = timing.returnAfter(step.returnAfter)
                    briefCandidate.at = now + brief
                    comeback = briefCandidate
                    stretch = maxOf(stretch, brief + 2.seconds)
                }
                if (advanced && step.seconds != null) {
                    recentChecks.addLast(
                        step.seconds.coerceIn(2, 300) to
                            (if (briefCandidate != null) step.returnAfter ?: 0 else 0)
                    )
                    if (recentChecks.size > 6) recentChecks.removeFirst()
                }
                nextChangeAt = now + stretch
            }
        } finally {
            speech?.cancel()
        }
    }

    private suspend fun retry(duration: Duration, explain: Boolean) {
        if (!explain) return delay(duration)
        val until = d.clock.elapsed() + duration
        while (true) {
            val left = until - d.clock.elapsed()
            ui.update {
                it.copy(autopilot = it.autopilot.copy(retryIn = left.takeIf { it > Duration.ZERO }))
            }
            if (left <= Duration.ZERO) return
            delay(minOf(1.seconds, left))
        }
    }

    private fun comebackCandidate(step: Decision): Comeback? {
        val ret = step.returnAfter ?: return null
        if (ret !in 2..15 || step.holdControl != null || step.tempo != null || step.air != 0)
            return null
        val live = engine.state.value
        val previous = live.score?.score ?: return null
        val next = step.score ?: return null
        if (live.members.isEmpty()) return null
        val unchanged =
            if (previous is LayeredScore && next is LayeredScore)
                previous.speed == next.speed && previous.samePhrase(next)
            else previous == next
        if (unchanged) return null
        return Comeback(
            at = Duration.ZERO,
            score = previous,
            // Without an explicit lane the vibrator follows the stroke; null would keep the brief
            // pattern instead of returning to Follow.
            vibration =
                live.vibration?.envelope?.copy(restart = false)
                    ?: VibrationEnvelope(VibrationMode.Follow, 0, 0, 0.0).takeIf {
                        step.vibration != null
                    },
            phraseSince = lastChange,
        )
    }

    /** A return needs no model, so a held or offline planner still brings a brief change back. */
    private suspend fun returnWhileHeld(epoch: Epoch, serial: Long) {
        val pending = comeback ?: return
        if (ui.value.chat.reply is ReplyState.Streaming || engine.state.value.edgeRequested) return
        delay((pending.at - d.clock.elapsed()).coerceAtLeast(Duration.ZERO))
        finishComeback(epoch, serial, pending)
    }

    /**
     * Leaves [back] pending if a revision overtakes compile so the next pass or Edge still sees it.
     */
    private suspend fun finishComeback(epoch: Epoch, serial: Long, back: Comeback) {
        if (!current(epoch, serial) || comeback !== back) return
        val returned = applyComeback(epoch, serial, back)
        if (!returned && !current(epoch, serial)) return
        if (comeback === back) comeback = null
        if (!returned) nextChangeAt = d.clock.elapsed()
    }

    private suspend fun applyComeback(epoch: Epoch, serial: Long, back: Comeback): Boolean {
        if (!current(epoch, serial)) return false
        if (
            !devices.playback.applyScore(
                epoch,
                back.score,
                MotionSource.Autopilot,
                false,
                back.vibration,
            ) {
                current(epoch, serial)
            }
        )
            return false
        holds = 0
        lastChange = back.phraseSince
        speeds.addLast(back.score.speed)
        if (speeds.size > 12) speeds.removeFirst()
        return true
    }

    private suspend fun countdown(epoch: Epoch, deadline: Duration, stopAt: Duration = deadline) {
        while (owner == epoch && engine.epoch == epoch && !isMotionOff()) {
            val now = d.clock.elapsed()
            val left = (deadline - now).coerceAtLeast(Duration.ZERO)
            val wait = (stopAt - now).coerceAtLeast(Duration.ZERO)
            ui.update { s ->
                if (owner != epoch || engine.epoch != epoch || isMotionOff()) return@update s
                s.copy(
                    autopilot =
                        s.autopilot.copy(
                            nextChangeIn = left,
                            finishTarget =
                                s.autopilot.finishTarget?.let {
                                    it.copy(
                                        remaining =
                                            (it.total - (now - origin)).coerceAtLeast(Duration.ZERO)
                                    )
                                },
                        )
                )
            }
            if (wait == Duration.ZERO) return
            delay(minOf(1.seconds, wait))
        }
    }

    private suspend fun speak(epoch: Epoch, serial: Long) {
        var next = "normal"
        while (current(epoch, serial)) {
            delay(timing.speech(next))
            if (ui.value.autopilot.status == AutopilotStatus.Held || comeback != null) continue
            val blocked = devices.playback.startRefusal()
            if (blocked != null) {
                devices.refused(blocked)
                pause(true)
                return
            }
            val type = if (ui.value.autopilot.checkIns == CheckIns.Talk) "talk" else "speech"
            val persona = d.settings.state.value.activePersona
            val requestedModel = model()
            val before = engine.state.value
            val answer = decision(type, persona)
            if (!current(epoch, serial) || model() != requestedModel) return
            if (answer is Planned.Failed && holdFailure(answer.failure, requestedModel)) return
            val step = (answer as? Planned.Step)?.decision ?: continue
            if (
                type == "speech" &&
                    (!before.sameMotion(engine.state.value) || !apply(epoch, serial, step))
            )
                continue
            next = step.next
            val text = step.reply.takeIf { it.isNotBlank() } ?: continue
            turns.saveCheckIn(text, persona) { current(epoch, serial) }
        }
    }

    private suspend fun apply(epoch: Epoch, serial: Long, step: Decision): Boolean {
        if (!current(epoch, serial)) return false
        step.holdControl?.let { chosen ->
            val info = model()?.info ?: return false
            if (
                !d.settings.state.value.values.allowAutomaticHolds ||
                    info.capability != CapabilityLevel.Advanced ||
                    !info.isReasoningOn ||
                    !ui.value.models.hasHoldPlanner ||
                    !reachable() ||
                    d.provider(model() ?: return false) !is PlanningProvider ||
                    !engine.state.value.canEdge() ||
                    engine.state.value.edgeRequested ||
                    ui.value.chat.reply is ReplyState.Streaming
            )
                return false
            if (chosen == "edge") {
                val before = engine.state.value.edgeRevision
                edge.set(epoch, true, true, MotionSource.Autopilot) {
                    if (engine.state.value.edgeRevision != before) revision.value++
                }
            } else {
                devices.playback.pause(epoch, MotionSource.Autopilot)
                if (engine.state.value.pausedPosition != null) refresh()
            }
            return if (chosen == "edge") engine.state.value.edgeRequested
            else engine.state.value.pausedPosition != null
        }
        if (step.tempo != null || step.air != 0) {
            val before = engine.state.value
            if (!devices.playback.applyTempo(epoch, step.tempo, step.air, MotionSource.Autopilot))
                return false
            val after = engine.state.value
            if (
                before.tempo?.plan?.score != after.tempo?.plan?.score ||
                    before.airBalance != after.airBalance
            ) {
                holds = 0
                lastChange = d.clock.elapsed()
            } else holds++
            return true
        }
        val score = step.score
        val previous = engine.state.value.score?.score
        if (score == null || score == previous) {
            val applied =
                step.vibration?.let {
                    devices.playback.applyVibration(epoch, it, MotionSource.Autopilot)
                } ?: true
            if (applied) {
                holds++
                paceHistory.recordHold(
                    engine.state.value,
                    ui.value.run.limits.topSpeed.value,
                    d.clock.elapsed(),
                )
            }
            return applied
        }
        if (
            !devices.playback.applyScore(
                epoch,
                score,
                MotionSource.Autopilot,
                true,
                step.vibration,
            ) {
                current(epoch, serial)
            }
        )
            return false
        holds = 0
        val eased = previous is LayeredScore && score is LayeredScore && score.isEasedFrom(previous)
        if (!eased) lastChange = d.clock.elapsed()
        speeds.addLast(score.speed)
        if (speeds.size > 12) speeds.removeFirst()
        return true
    }

    private suspend fun decision(
        purpose: String,
        persona: PersonaRef = d.settings.state.value.activePersona,
    ): Planned {
        val selected = model() ?: return Planned.Missed
        val now = d.clock.elapsed()
        val advanced =
            purpose == "plan" &&
                selected.info.capability == CapabilityLevel.Advanced &&
                ui.value.settings.motionMode != MotionMode.Tempo
        val frequency = ui.value.autopilot.changeFrequency
        val live = engine.state.value
        val topSpeed = ui.value.run.limits.topSpeed.value
        val sharedLayered =
            advanced &&
                ui.value.settings.motionMode == MotionMode.Layered &&
                d.models.state.value.chat == selected.info.id
        val recentPace = if (sharedLayered) paceHistory.matched(live, topSpeed, now) else null
        val activeLayered = live.score?.score as? LayeredScore
        val strokeNote =
            if (
                sharedLayered &&
                    activeLayered != null &&
                    paceHistory.hasRecentChat() &&
                    live.members.isNotEmpty()
            )
                strokePaceNote(activeLayered, devices.playback.calibration(live.members), topSpeed)
            else null
        val finish = ui.value.autopilot.finishTarget?.total
        val facts =
            PlanFacts(
                now - origin,
                now - lastChange,
                holds,
                speeds.toList(),
                finish,
                if (advanced) 2 else timing.floor(frequency),
                purpose,
                usualWindow = if (advanced) timing.window(frequency) else null,
                recentPace = recentPace,
                recentChecks = if (advanced) recentChecks.toList() else emptyList(),
                fittedTrendNote =
                    if (sharedLayered) paceHistory.fittedTrendNote(live, now) else null,
                strokePaceNote = strokeNote,
                fullBuildupNote =
                    if (sharedLayered) fullBuildupNote(now - origin, finish) else null,
            )
        return turns.request(selected, persona, facts, standing)
    }
}

private fun EngineState.sameMotion(other: EngineState): Boolean =
    score === other.score &&
        vibration === other.vibration &&
        tempo?.plan === other.tempo?.plan &&
        airBalance == other.airBalance &&
        epoch == other.epoch &&
        streamGeneration == other.streamGeneration &&
        edgeRevision == other.edgeRevision &&
        members == other.members &&
        owners == other.owners &&
        journal?.runId == other.journal?.runId
