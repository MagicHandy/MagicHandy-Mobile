package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.Banner
import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DeviceStatus
import com.magichandy.mobile.core.api.DeviceSummary
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.InterruptedRun
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.api.RunMembership
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.RunState
import com.magichandy.mobile.core.api.StopOutcome
import com.magichandy.mobile.core.motion.EngineState
import com.magichandy.mobile.core.motion.canEdge
import com.magichandy.mobile.core.ports.RunJournal
import com.magichandy.mobile.core.ports.TimedDevice

internal fun EngineState.hasTempoLead(preferred: DeviceId?): Boolean {
    val id = preferred?.takeIf { it in members } ?: members.firstOrNull()
    return owners[id]?.device?.family == DeviceFamily.VacuGlide
}

/**
 * Compare the newest accepted target with the last batch actually dispatched to the lead device.
 */
internal fun RunState.withPendingPace(engine: EngineState, tempoLead: Boolean): RunState {
    val next = engine.score?.score?.speed?.coerceAtMost(limits.topSpeed.value)
    val pending =
        if (
            phase != RunPhase.Idle &&
                phase != RunPhase.Paused &&
                engine.members.isNotEmpty() &&
                engine.pausedPosition == null &&
                !tempoLead &&
                !engine.edgeRequested &&
                next != null &&
                next > 0 &&
                next != commandedPace?.value
        )
            Percent(next)
        else null
    return if (pending != pendingPace) copy(pendingPace = pending) else this
}

/** Project physical evidence independently from the motion phase shown by the UI. */
internal fun AppState.withRunEvidence(
    engine: EngineState,
    restored: RunJournal?,
    lead: DeviceId?,
): AppState {
    val updated =
        copy(
            motionFault = engine.fault?.takeIf { engine.faultVisible },
            lastMotionFault = engine.fault ?: lastMotionFault,
            run =
                run.withPendingPace(
                        engine,
                        engine.hasTempoLead(lead),
                    )
                    .projectHold(engine, lead),
            banners =
                when {
                    !engine.resumePositionMissed || !engine.canResume ->
                        banners - Banner.ResumePositionNotReached
                    Banner.ResumePositionNotReached in banners -> banners
                    else -> listOf(Banner.ResumePositionNotReached) + banners
                },
            stopReceipt = engine.receipt,
            interruptedRun = restored?.let { interrupted(it, engine) },
        )
    if (engine.members.isEmpty())
        return updated.copy(
            run =
                updated.run.copy(
                    phase = RunPhase.Idle,
                    commandedPace = null,
                    pendingPace = null,
                    source = null,
                    isPlanningHeld = false,
                ),
            devices = devices.copy(devices = devices.devices.map { it.afterStop(engine) }),
        )
    if (engine.pausedPosition == null) return updated
    return updated.copy(
        run = updated.run.copy(phase = RunPhase.Paused, commandedPace = null, pendingPace = null),
        devices =
            devices.copy(
                devices =
                    devices.devices.map { row ->
                        if (row.id !in engine.members) row
                        else
                            row.copy(
                                status =
                                    if (row.id in engine.confirmed) DeviceStatus.Paused
                                    else row.status,
                                output = null,
                                membership = RunMembership.InRun(row.id == lead),
                            )
                    }
            ),
    )
}

internal fun RunState.projectHold(engine: EngineState, lead: DeviceId? = null): RunState {
    val owner = engine.owners[lead ?: engine.members.firstOrNull()] as? TimedDevice
    val hold =
        engine.hold?.let { original ->
            if (owner?.device?.family != DeviceFamily.VacuGlide) original
            else
                original.copy(
                    holdPace = owner.nativeTempo(original.holdPace, limits) ?: original.holdPace,
                    minimumPace =
                        owner.nativeTempo(original.minimumPace, limits) ?: original.minimumPace,
                    returnPace =
                        owner.nativeTempo(original.returnPace, limits) ?: original.returnPace,
                    departingPace =
                        owner.nativeTempo(original.departingPace, limits) ?: original.departingPace,
                )
        }
    val projected =
        copy(
            hold = hold,
            canEdge = engine.canEdge(),
            adjustingHold = engine.adjustingHold,
            canResumeMotion = engine.canResume,
            pausedBy = engine.pausedPosition?.pausedBy,
        )
    if (engine.pausedPosition != null || engine.members.isEmpty()) return projected
    if (hold == null) {
        val returning = this.hold?.takeIf { it.phase == HoldPhase.Returning } ?: return projected
        return projected.copy(
            phase = RunPhase.Playing,
            commandedPace = returning.returnPace,
            pendingPace = null,
        )
    }
    return when (hold.phase) {
        HoldPhase.Queued ->
            projected.copy(
                phase = RunPhase.Playing,
                commandedPace = hold.departingPace,
                pendingPace = hold.holdPace,
            )
        HoldPhase.Slowing -> projected.copy(phase = RunPhase.Edging, pendingPace = hold.holdPace)
        HoldPhase.Holding ->
            projected.copy(
                phase = RunPhase.Edging,
                commandedPace = hold.holdPace,
                pendingPace = null,
            )
        HoldPhase.Returning ->
            projected.copy(
                phase = RunPhase.Playing,
                commandedPace = hold.departingPace,
                pendingPace = hold.returnPace,
            )
        else -> projected
    }
}

private fun DeviceSummary.afterStop(engine: EngineState): DeviceSummary =
    when {
        id in engine.retired && id in engine.owners ->
            copy(status = DeviceStatus.Lost, membership = RunMembership.NotInRun, output = null)
        status == DeviceStatus.Playing ||
            status == DeviceStatus.Paused ||
            membership is RunMembership.InRun ->
            copy(status = DeviceStatus.Connected, membership = RunMembership.NextRun, output = null)
        else -> this
    }

private fun AppState.interrupted(journal: RunJournal, engine: EngineState): InterruptedRun {
    val known =
        (interruptedRun?.outcomes.orEmpty() + engine.evidence?.outcomes.orEmpty()).associateBy {
            it.device
        }
    val outcomes =
        journal.devices
            .filterNot { it.id in engine.reconciled }
            .mapNotNull { known[it.id] }
            .sortedWith(
                compareBy(
                    { it.outcome == StopOutcome.Confirmed || it.family != DeviceFamily.VacuGlide },
                    { it.outcome },
                )
            )
    return InterruptedRun(journal.at, outcomes, journal.autopilot)
}
