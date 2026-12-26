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
    private var lastHoldCount = -1

    fun clear() {
        paceHistory.clear()
        lastMeasured = null
        lastHoldCount = -1
    }

    fun matched(state: EngineState, topSpeed: Int, holds: Int): JsonArray? {
        val pace = state.appliedPace ?: return null
        if (
            state.score !== pace.request ||
                state.edgeRequested ||
                state.pendingEditAt != null ||
                pace.request.score.speed > topSpeed ||
                state.members.isEmpty()
        )
            return null
        if (
            state.members.none {
                state.owners[it]?.device?.family in
                    setOf(
                        DeviceFamily.Handy,
                        DeviceFamily.AutoblowUltra,
                        DeviceFamily.LinearActuator,
                    )
            }
        )
            return null
        if (pace.request !== lastMeasured || holds != lastHoldCount) {
            paceHistory.addLast(
                buildJsonObject {
                    put("setting", pace.request.score.speed)
                    put("fitted_mean", (pace.fitted * 10).roundToInt() / 10.0)
                    if (pace.request !== lastMeasured && pace.request.source == MotionSource.Chat)
                        put("from_chat", true)
                }
            )
            lastMeasured = pace.request
            lastHoldCount = holds
            if (paceHistory.size > 6) paceHistory.removeFirst()
        }
        return JsonArray(paceHistory.toList())
    }
}
