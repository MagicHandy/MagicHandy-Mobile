// Ported from internal/motion/{flow_shape_transition,gesture_handoff,transition}.go at 1b80d72e.
package com.magichandy.mobile.core.motion

import com.magichandy.mobile.core.api.ConnectionKind
import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.Limits
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.ports.DeviceRef
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.SemanticScore
import com.magichandy.mobile.core.score.atSpeed
import kotlin.math.abs
import kotlin.math.ceil

internal data class ScoreRequest(
    val score: SemanticScore,
    val source: MotionSource,
    val prepared: ContinuousPlan,
)

internal data class AppliedPace(val request: ScoreRequest, val fitted: Double)

internal data class PathSection(val start: Long, val path: ContinuousPath, val offset: Long)

internal data class FrozenScore(val sections: List<PathSection>, val score: SemanticScore)

/** A bounded set of already submitted or upcoming path sections, owned by the output lane. */
internal class ScoreTimeline(
    pace: Int,
    private val model: HandyModel,
    position: PlaybackPosition,
) : ContinuousPath {
    private val manual = ManualTimeline(pace, model, position)
    @Volatile
    private var sections: List<PathSection> =
        position.frozen?.sections ?: listOf(PathSection(0, manual, 0))
    @Volatile private var selected: SemanticScore? = position.frozen?.score
    private var selectedPaceLimit: Int =
        (position.frozen?.sections?.lastOrNull()?.path as? ContinuousPlan)?.paceLimit ?: 0
    var handoffMillis: Long = 0
        private set

    var settledMillis: Long = 0
        private set

    @Volatile private var holdReference: ContinuousPlan? = position.holdBaseline
    private var fittedRevision: Long = -1
    private var fittedPace: Int = -1
    private var fitted: Pair<LayeredScore, ContinuousPlan>? = null

    override val maximumVelocity = model.travelRate(100)
    override val accelerationBound
        get() = sections.maxOf { it.path.accelerationBound }

    private fun section(at: Long) = sections.lastOrNull { it.start <= at } ?: sections.first()

    /**
     * The Original Handy prefers a sparse stream. Bluetooth can afford a point close to each turn.
     */
    fun bufferedSampler(devices: List<DeviceRef>): BufferedSampler {
        val only = devices.singleOrNull()
        val fit =
            if (model != HandyModel.Original || only?.family != DeviceFamily.Handy)
                BufferedFit.Precise
            else
                when (only.connection) {
                    ConnectionKind.HandyCloud -> BufferedFit.Sparse
                    ConnectionKind.Bluetooth -> BufferedFit.SparseWithRoundedTurns
                    else -> BufferedFit.Precise
                }
        return BufferedSampler(this, fit)
    }

    override fun sparsePositionTolerance(start: Long, end: Long): Double {
        val active = section(start)
        if (sections.any { it.start > start && it.start < end }) return precisePositionTolerance
        return active.path.sparsePositionTolerance(start + active.offset, end + active.offset)
    }

    override fun accelerationBoundBetween(start: Long, end: Long): Double {
        val paths = sections
        return paths.indices
            .filter {
                paths[it].start <= end && (paths.getOrNull(it + 1)?.start ?: Long.MAX_VALUE) > start
            }
            .maxOfOrNull {
                paths[it]
                    .path
                    .accelerationBoundBetween(start + paths[it].offset, end + paths[it].offset)
            } ?: 7500.0
    }

    override fun stateAt(at: Long): CurveState = section(at).let { it.path.stateAt(at + it.offset) }

    override fun legPeakSpeed(at: Long): Double =
        section(at).let { it.path.legPeakSpeed(at + it.offset) }

    override fun sampleAt(timeMillis: Long): CurvePoint {
        val s = section(timeMillis)
        return s.path.sampleAt(timeMillis + s.offset).copy(timeMillis = timeMillis)
    }

    override fun knotTimes(start: Long, end: Long): Set<Long> = buildSet {
        val path = sections
        for ((i, s) in path.withIndex()) {
            val lo = maxOf(start, s.start)
            val hi = minOf(end, path.getOrNull(i + 1)?.start ?: end)
            if (lo >= hi) continue
            if (s.start in start until end) add(s.start)
            for (at in s.path.knotTimes(lo + s.offset, hi + s.offset)) add(at - s.offset)
        }
    }

    override fun isReleasableHandoff(timeMillis: Long): Boolean {
        val path = sections
        val index = path.indexOfFirst { it.start == timeMillis }
        if (index <= 0) return false
        val prior = path[index - 1]
        val priorAt = timeMillis + prior.offset
        if (priorAt in prior.path.knotTimes(priorAt, priorAt + 1)) return false
        return abs(stateAt(timeMillis).velocity) > 1e-9
    }

    fun positionAt(millis: Long): PlaybackPosition {
        val score = selected ?: return manual.positionAt(millis).copy(holdBaseline = holdReference)
        val path = sections
        val index = path.indexOfLast { it.start <= millis }.coerceAtLeast(0)
        val frozen =
            path.drop(index).map {
                it.copy(start = maxOf(0, it.start - millis), offset = it.offset + millis)
            }
        return PlaybackPosition(
            band = score.low..score.high,
            frozen = FrozenScore(frozen, score),
            holdBaseline = holdReference,
        )
    }

    fun manual(pace: Int, unsent: Long, played: Long, band: IntRange) =
        manual.retarget(pace, unsent, played, band)

    fun update(
        state: EngineState,
        limits: Limits,
        test: Boolean,
        unsent: Long,
        played: Long,
    ): ManualTarget? {
        val request = state.score
        val nativeOnly =
            state.tempo != null &&
                state.members.none {
                    state.owners[it]?.device?.family in
                        setOf(
                            DeviceFamily.Handy,
                            DeviceFamily.LinearActuator,
                            DeviceFamily.AutoblowUltra,
                        )
                }
        val hold = state.hold?.takeIf { state.edgeRequested && !test && !nativeOnly }
        if (hold == null) holdReference = null
        if (
            hold != null &&
                (fittedRevision != state.edgeRevision ||
                    fittedPace != minOf(hold.holdPace.value, limits.topSpeed.value))
        ) {
            val outgoing =
                holdReference
                    ?: (section(unsent).path as? ContinuousPlan
                        ?: request?.prepared
                        ?: manual.planAt(unsent))
            holdReference = outgoing
            val original =
                request?.score
                    ?: LayeredScore(
                        low = 0,
                        high = 100,
                        speed = hold.returnPace.value,
                        floor = 100,
                        ceiling = 100,
                        layers = emptyList(),
                    )
            fittedRevision = state.edgeRevision
            fittedPace = minOf(hold.holdPace.value, limits.topSpeed.value)
            fitted =
                if (fittedPace > 0)
                    fitHold(original, outgoing, fittedPace, model, manual = request == null)
                else null
            if (fitted == null) throw HoldUnavailable()
        }
        if (request == null || test) {
            val fit = fitted?.first?.takeIf { hold != null }
            val target =
                if (fit == null) ManualTarget.from(limits, test, state.edgeRequested && !nativeOnly)
                else ManualTarget(Percent(fit.speed), fit.low..fit.high, true)
            if (target.pace.value == 0) return null
            manual(target.pace.value, unsent, played, target.band)
            handoffMillis = manual.handoffMillis
            settledMillis = manual.settledMillis
            return target
        }
        val speed = minOf(request.score.speed, limits.topSpeed.value)
        if (speed == 0) return null
        val desired =
            if (hold != null) fitted?.first ?: throw HoldUnavailable()
            else request.score.atSpeed(speed)
        val paceTightened =
            hold == null &&
                desired is LayeredScore &&
                desired.paceCentered &&
                desired.paceVariation > 0 &&
                selectedPaceLimit > limits.topSpeed.value
        if (desired != selected || paceTightened) {
            val plan =
                if (hold != null) requireNotNull(fitted).second
                else if (
                    desired == request.score && request.prepared.paceLimit <= limits.topSpeed.value
                )
                    request.prepared
                else compileScore(desired, model, limits.topSpeed.value) ?: return null
            if (!install(desired, plan, unsent, played, force = paceTightened)) return null
        }
        return ManualTarget(
            Percent(desired.speed),
            desired.low..desired.high,
            state.edgeRequested,
            request.source,
            request.score.speed,
        )
    }

    /** A limit change, hold or pending target must not inherit another score's estimate. */
    fun matchedPace(request: ScoreRequest?): AppliedPace? {
        if (request == null || selected != request.score || selected !is LayeredScore) return null
        val plan = sections.last().path as? ContinuousPlan ?: return null
        return AppliedPace(request, plan.fittedSpeed(model))
    }

    fun install(
        score: SemanticScore,
        plan: ContinuousPlan,
        unsent: Long,
        played: Long,
        force: Boolean = false,
    ): Boolean {
        if (!force && score == selected) return true
        if (unsent == 0L && selected == null) {
            sections = listOf(PathSection(0, plan, 0))
            selected = score
            selectedPaceLimit = plan.paceLimit
            return true
        }
        val turns = knotTimes(unsent, unsent + 60_000).sorted().take(3)
        for (turn in turns) {
            val direction = sampleAt(turn + 5).position - sampleAt(turn).position
            if (direction == 0.0) continue
            // Keep queued sections intact. Use the first feasible point on the outgoing leg.
            for (delay in listOf(0L, 1L, 25L, 50L, 100L)) {
                val at = turn + delay
                val current = section(at)
                val state = stateAt(at)
                if (state.velocity * direction < -1e-9) continue
                val phase =
                    when (val path = current.path) {
                        is ContinuousPlan -> path.phaseAt(at + current.offset)
                        is ManualTimeline -> path.positionAt(at + current.offset).phase
                        else -> 0.0
                    }
                val join = join(plan, state, direction, at, phase) ?: continue
                handoffMillis = join.first().start
                settledMillis = join.last().start
                val previous = sections
                val fromIndex = previous.indexOfLast { it.start <= played }.coerceAtLeast(0)
                val upto = previous.indexOf(current)
                sections =
                    previous.subList(minOf(fromIndex, upto), upto + 1).filter { it.start < at } +
                        join
                selected = score
                selectedPaceLimit = plan.paceLimit
                return true
            }
        }
        return false
    }

    private fun join(
        plan: ContinuousPlan,
        from: CurveState,
        direction: Double,
        at: Long,
        phase: Double,
    ): List<PathSection>? {
        val turns = plan.knotTimes(0, plan.periodMillis).sorted()
        val cycleTime = phase * plan.periodMillis
        val slot = turns.indexOfLast { it <= cycleTime }.coerceAtLeast(0)
        val candidates =
            (listOf(0, 1, -1, 2, -2, 3, -3, 4, -4))
                .map { Math.floorMod(slot + it, turns.size) }
                .distinct()
        for (i in candidates) {
            val first = turns[i]
            val end = turns[(i + 1) % turns.size]
            val left = plan.stateAt(first)
            val right = plan.stateAt(end)
            if (
                (right.position - left.position) * direction <= 0 ||
                    (right.position - from.position) * direction <= 0
            )
                continue
            if (
                abs(left.position - from.position) < 1e-7 &&
                    abs(left.velocity - from.velocity) < 1e-9 &&
                    abs(left.acceleration - from.acceleration) < 1e-10
            )
                return listOf(PathSection(at, plan, first - at))
            val duration = if (end > first) end - first else end + plan.periodMillis - first
            val preferred =
                maxOf(
                    100L,
                    ceil(
                            duration * abs(right.position - from.position) /
                                abs(right.position - left.position)
                        )
                        .toLong(),
                )
            val ceiling =
                minOf(
                    maximumVelocity,
                    maxOf(
                        legPeakSpeed(at),
                        plan.legPeakSpeed(first + 1),
                        abs(from.velocity) * 1000,
                    ),
                )
            val bridge = TurnBridge.fit(from, right, preferred, ceiling) ?: continue
            val arrival = at + bridge.duration
            return listOf(PathSection(at, bridge, -at), PathSection(arrival, plan, end - arrival))
        }
        return null
    }
}
