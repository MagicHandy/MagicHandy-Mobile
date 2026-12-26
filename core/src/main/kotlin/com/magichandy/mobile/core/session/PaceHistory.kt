// Applied pace evidence for internal/chat/autopilot_motion_facts.go at 30ec7bcf.
package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.motion.EngineState
import com.magichandy.mobile.core.motion.ScoreRequest
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Session-owned. Failed retries and early drafts do not count as additional holds. */
internal class PaceHistory {
    private val paceHistory = ArrayDeque<JsonObject>()
    private var lastMeasured: ScoreRequest? = null
    private var lastFitted: Double? = null

    fun clear() {
        paceHistory.clear()
        lastMeasured = null
        lastFitted = null
    }

    /** Records each accepted Layered loop once when the engine confirms its batch. */
    fun observe(state: EngineState, topSpeed: Int) {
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
        )
        lastMeasured = pace.request
        lastFitted = pace.fitted
    }

    /** Carries the latest applied fit through an Autopilot hold without attributing older Chat. */
    fun recordHold(state: EngineState, topSpeed: Int) {
        observe(state, topSpeed)
        val current = state.score ?: return
        if (state.edgeRequested || current.score.speed > topSpeed || !state.hasLinearMember())
            return
        val fitted =
            state.appliedPace?.takeIf { it.request === current }?.fitted
                ?: lastFitted?.takeIf { lastMeasured?.score?.speed == current.score.speed }
                ?: return
        append(setting = current.score.speed, fitted = fitted, fromChat = false)
    }

    fun matched(state: EngineState, topSpeed: Int): JsonArray? {
        observe(state, topSpeed)
        if (state.edgeRequested || !state.hasLinearMember()) return null
        val activeSpeed = state.score?.score?.speed
        if (activeSpeed != null && activeSpeed > topSpeed) return null
        if (paceHistory.isEmpty()) return null
        return JsonArray(paceHistory.toList())
    }

    private fun append(setting: Int, fitted: Double, fromChat: Boolean) {
        paceHistory.addLast(
            buildJsonObject {
                put("setting", setting)
                put("fitted_mean", (fitted * 10).roundToInt() / 10.0)
                if (fromChat) put("from_chat", true)
            }
        )
        if (paceHistory.size > 6) paceHistory.removeFirst()
    }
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
