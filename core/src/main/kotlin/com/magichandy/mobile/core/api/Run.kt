package com.magichandy.mobile.core.api

import kotlin.time.Duration
import kotlin.time.Instant

/**
 * What the app is commanding now, for the Now playing strip and Live.
 *
 * @property commandedPace the lead device's commanded pace; null while nothing plays.
 * @property source who set the current motion; null while nothing plays.
 * @property limits caps that apply to every source: you, chat and Autopilot.
 * @property recentChanges meaningful changes in this run, newest first, bounded.
 * @property isPlanningHeld Autopilot's planning is held: the model connection dropped, or the model
 *   refused for a reason that needs a fix. [phase] says whether the current segment still plays.
 */
public data class RunState(
    public val phase: RunPhase,
    public val commandedPace: Percent?,
    public val source: MotionSource?,
    public val limits: Limits,
    public val recentChanges: List<RunEvent>,
    public val isPlanningHeld: Boolean,
    /**
     * An accepted stroke pace waiting for an output batch. [commandedPace] still describes the last
     * dispatched batch.
     */
    public val pendingPace: Percent? = null,
    /**
     * Current hold request and the explicit Return destination, including across a reversible
     * Pause.
     */
    public val hold: MotionHold? = null,
    /** A moving hold is available only for an active linear or native-tempo participant. */
    public val canEdge: Boolean = true,
    /** A user-requested hold adjustment is awaiting the selected model. */
    public val adjustingHold: Boolean = false,
    /**
     * True only after all participants confirm Pause and all prior admitted writes have drained.
     */
    public val canResumeMotion: Boolean = true,
    /** Source of the current reversible Pause. Cleared when motion resumes or the run ends. */
    public val pausedBy: MotionSource? = null,
)

/** Progress across the run's participating outputs, following acknowledged commands. */
public enum class HoldPhase {
    Queued,
    Slowing,
    Holding,
    Returning,
    Unavailable,
}

/** Pace and ownership of a reversible moving hold. Percentages use the active output's family. */
public data class MotionHold(
    public val phase: HoldPhase,
    public val returnPace: Percent,
    public val holdPace: Percent,
    public val source: MotionSource,
    public val departingPace: Percent = returnPace,
    /** Lowest commanded pace of this output family. Native motor tempo can start above 1%. */
    public val minimumPace: Percent = Percent(1),
) {
    /** True while this moving hold owns Return, including when a reversible Pause covers it. */
    public val isRequested: Boolean
        get() =
            phase == HoldPhase.Queued || phase == HoldPhase.Slowing || phase == HoldPhase.Holding

    /** Whether a strictly gentler or faster change fits this settled hold and the current cap. */
    public fun allowsAdjustment(gentler: Boolean, topSpeed: Percent): Boolean {
        val maximum = minOf(returnPace.value, topSpeed.value)
        return phase == HoldPhase.Holding &&
            holdPace.value in minimumPace.value..maximum &&
            if (gentler) holdPace.value > minimumPace.value else holdPace.value < maximum
    }
}

/** The run's motion state. Edging is the gentle hold. */
public enum class RunPhase {
    Idle,
    Playing,
    Paused,
    Edging,
}

/** Who set the current motion. */
public enum class MotionSource {
    You,
    Chat,
    Autopilot,
}

/** Limits that every source obeys. Edits while idle never start motion. */
@kotlinx.serialization.Serializable
public data class Limits(
    public val topSpeed: Percent,
    public val strokeLow: Percent,
    public val strokeHigh: Percent,
)

/** One of the three limits on Live. */
public enum class LimitKind {
    TopSpeed,
    StrokeLow,
    StrokeHigh,
}

/** A one-step change on a stepper. The core owns the step size. */
public enum class StepDirection {
    Down,
    Up,
}

/**
 * One meaningful change in the current run, for Recent changes on Live.
 *
 * @property requested what the source asked for, when a limit changed it; null otherwise.
 * @property limitedBy the limit that applied, if any.
 */
public data class RunEvent(
    public val at: Instant,
    public val source: MotionSource,
    public val control: ControlKind,
    public val commanded: Int,
    public val requested: Int?,
    public val limitedBy: LimitKind?,
)

/**
 * Autopilot's state and settings.
 *
 * @property nextChangeIn time until the planner's next change; null while off, paused or held.
 * @property finishTarget the optional finish target; null when off.
 */
public data class AutopilotState(
    public val status: AutopilotStatus,
    public val nextChangeIn: Duration?,
    public val finishTarget: FinishTarget?,
    public val changeFrequency: ChangeFrequency,
    public val checkIns: CheckIns,
    /** Separate, saved authority for the planner to choose a hold between messages. */
    public val allowAutomaticHolds: Boolean = false,
    /** Remaining delay before retrying a rejected motion decision, absent during other holds. */
    public val retryIn: Duration? = null,
)

/**
 * Autopilot's state. Held means planning waits: for the model connection to return, or, after
 * [Banner.PlanningFailed], for the person to fix what the model refused.
 */
public enum class AutopilotStatus {
    Off,
    Active,
    Paused,
    Held,
}

/** How often Autopilot changes motion, from 1 (rarely) to 8 (often). Auto timing picks when. */
@JvmInline
@kotlinx.serialization.Serializable
public value class ChangeFrequency(public val level: Int) {
    init {
        require(level in MIN..MAX) { "Change frequency must be $MIN..$MAX, was $level" }
    }

    public companion object {
        public const val MIN: Int = 1
        public const val MAX: Int = 8
    }
}

/** Messages from the persona while Autopilot runs. TalkAndAdjust may also change motion. */
public enum class CheckIns {
    Off,
    Talk,
    TalkAndAdjust,
}

/** A finish target, not an automatic stop. [remaining] is null until a run starts. */
public data class FinishTarget(public val total: Duration, public val remaining: Duration?)
