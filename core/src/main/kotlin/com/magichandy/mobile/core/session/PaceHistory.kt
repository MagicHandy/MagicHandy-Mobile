// Applied pace evidence for internal/chat/autopilot_motion_facts.go (v1.4.0–v1.5.0).
package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.motion.EngineState
import com.magichandy.mobile.core.motion.HandyModel
import com.magichandy.mobile.core.motion.ScoreRequest
import com.magichandy.mobile.core.motion.strokePaces
import com.magichandy.mobile.core.score.LayeredScore
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Session-owned. Failed retries and early drafts do not count as additional holds. */
internal class PaceHistory {
    private data class Entry(
        val setting: Int,
        val fitted: Double,
        val fromChat: Boolean,
        val at: Duration,
    )

    private val entries = ArrayDeque<Entry>()
    private var lastMeasured: ScoreRequest? = null
    private var lastFitted: Double? = null

    fun clear() {
        entries.clear()
        lastMeasured = null
        lastFitted = null
    }

    /** Records each accepted Layered loop once when the engine confirms its batch. */
    fun observe(state: EngineState, topSpeed: Int, now: Duration) {
        val pace = state.appliedPace ?: return
        if (
            state.score !== pace.request ||
                state.edgeRequested ||
                pace.request.score.speed > topSpeed ||
                !state.hasLinearMember()
        )
            return
        if (pace.request === lastMeasured) return
        append(
            setting = pace.request.score.speed,
            fitted = pace.fitted,
            fromChat = pace.request.source == MotionSource.Chat,
            at = now,
        )
        lastMeasured = pace.request
        lastFitted = pace.fitted
    }

    /** Carries the latest applied fit through an Autopilot hold without attributing older Chat. */
    fun recordHold(state: EngineState, topSpeed: Int, now: Duration) {
        observe(state, topSpeed, now)
        val current = state.score ?: return
        if (state.edgeRequested || current.score.speed > topSpeed || !state.hasLinearMember())
            return
        val fitted =
            state.appliedPace?.takeIf { it.request === current }?.fitted
                ?: lastFitted?.takeIf { lastMeasured?.score?.speed == current.score.speed }
                ?: return
        append(setting = current.score.speed, fitted = fitted, fromChat = false, at = now)
    }

    fun matched(state: EngineState, topSpeed: Int, now: Duration): JsonArray? {
        observe(state, topSpeed, now)
        if (state.edgeRequested || !state.hasLinearMember()) return null
        val activeSpeed = state.score?.score?.speed
        if (activeSpeed != null && activeSpeed > topSpeed) return null
        if (entries.isEmpty()) return null
        return JsonArray(
            entries.map { e ->
                buildJsonObject {
                    put("setting", e.setting)
                    put("fitted_mean", (e.fitted * 10).roundToInt() / 10.0)
                    if (e.fromChat) put("from_chat", true)
                }
            }
        )
    }

    fun hasRecentChat(): Boolean = entries.any { it.fromChat }

    /**
     * Reports measured travel rise/ease on the latest accepted change and protects a just-delivered
     * chat speed increase as the new ground to play around (desktop v1.5.0 `writeFittedTrend`).
     */
    fun fittedTrendNote(state: EngineState, now: Duration): String? {
        if (entries.size < 2) return null
        val previous = entries[entries.size - 2]
        val latest = entries.last()
        val activeSpeed = state.score?.score?.speed ?: return null
        if (latest.fitted <= 0.0 || previous.fitted <= 0.0 || latest.setting != activeSpeed)
            return null
        val age = now - latest.at
        if (age > 60.seconds) return null
        val delta = latest.fitted - previous.fitted
        return when {
            delta > 1.0 ->
                buildString {
                    append("Estimated mean travel rose on the last change.")
                    if (latest.fromChat && age <= 20.seconds) {
                        append(
                            " If chat just delivered a requested speed increase, that pace is the new ground: let it land, then play around it. A dip is welcome when it climbs back there or past it. Length, region and sequence stay yours to develop. Follow newer directions and ongoing builds."
                        )
                    }
                }
            delta < -1.0 -> "Estimated mean travel eased on the last change."
            else -> null
        }
    }

    private fun append(setting: Int, fitted: Double, fromChat: Boolean, at: Duration) {
        entries.addLast(Entry(setting, fitted, fromChat, at))
        if (entries.size > 6) entries.removeFirst()
    }
}

/**
 * Summarizes where stroke length starts to cost mean travel at the active Layered setting and
 * directional rates (desktop v1.5.0 `writeStrokePaces`). Shown only while a chat pace is recent.
 */
internal fun strokePaceNote(score: LayeredScore, model: HandyModel, topSpeed: Int): String? {
    val paces = strokePaces(score, model, topSpeed)
    if (paces.size < 2) return null
    val longest = paces.last()
    var free = paces.lastIndex
    while (free > 0 && paces[free - 1].effectivePercent >= 0.95 * longest.effectivePercent) free--
    val rates =
        if (score.upRate != 100 || score.downRate != 100) " and these direction rates" else ""
    if (free == 0)
        return "At this setting$rates, strokes of any length from ${paces[0].lengthPercent} points up hold the same mean pace, so length, region and sequence can vary without losing travel."
    return buildString {
        if (free == paces.lastIndex)
            append(
                "At this setting$rates, only the longest strokes reach a mean pace of about ${longest.effectivePercent.roundToInt()}."
            )
        else
            append(
                "At this setting$rates, strokes of ${paces[free].lengthPercent} points or longer all hold a mean pace of about ${longest.effectivePercent.roundToInt()}, so vary length freely there."
            )
        append(" Turns limit shorter ones to about ")
        append(
            "${paces[free - 1].effectivePercent.roundToInt()} at ${paces[free - 1].lengthPercent} points"
        )
        for (i in free - 2 downTo 0) {
            append(if (i == 0) " and " else ", ")
            append("${paces[i].effectivePercent.roundToInt()} at ${paces[i].lengthPercent}")
        }
        append(
            ". Mix those in for contrast rather than as the whole pattern when pace should hold."
        )
    }
}

internal fun fullBuildupNote(elapsed: Duration, finish: Duration?): String? {
    if (finish == null || elapsed < finish) return null
    return "At full buildup, honor any active hold, easing request, chosen contrast or speed constraint first. Otherwise bring mean travel up strongly now, in this decision, at the high end of saved limits. Ease deep unrequested slowdowns: a high setting alone can still feel slow. Strong does not mean uniform. One light accent, such as a direction or group rate of 90 to 95 or a pace wave with a low rate of 85 to 90, still keeps over 90% of the travel, so keep or introduce one; a short dip that comes back as strong is fine too. Preserve the requested stroke shape, then keep developing length, region and sequence over later stretches instead of settling on one pattern."
}

private fun EngineState.hasLinearMember(): Boolean =
    members.isNotEmpty() &&
        members.any {
            owners[it]?.device?.family in
                setOf(
                    DeviceFamily.Handy,
                    DeviceFamily.AutoblowUltra,
                    DeviceFamily.LinearActuator,
                )
        }
