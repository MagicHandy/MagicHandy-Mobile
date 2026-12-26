// Ported from internal/chat/{autopilot_service,autopilot_motion_facts,autopilot_timing}.go.
package com.magichandy.mobile.core.autopilot

import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.api.ProviderReplyFailure
import com.magichandy.mobile.core.chat.ChatContract
import com.magichandy.mobile.core.chat.ConversationWindow
import com.magichandy.mobile.core.chat.TurnContext
import com.magichandy.mobile.core.chat.accepts
import com.magichandy.mobile.core.chat.context
import com.magichandy.mobile.core.chat.editGroups
import com.magichandy.mobile.core.chat.edited
import com.magichandy.mobile.core.chat.modelObject
import com.magichandy.mobile.core.chat.tempoProposal
import com.magichandy.mobile.core.chat.vibration
import com.magichandy.mobile.core.chat.withChoice
import com.magichandy.mobile.core.chat.withinBudget
import com.magichandy.mobile.core.chat.withoutNullFields
import com.magichandy.mobile.core.chat.word
import com.magichandy.mobile.core.ports.ModelRequest
import com.magichandy.mobile.core.ports.PlanningProvider
import com.magichandy.mobile.core.ports.SavedModel
import com.magichandy.mobile.core.ports.TextMessage
import com.magichandy.mobile.core.ports.TextResult
import com.magichandy.mobile.core.ports.TextRole
import com.magichandy.mobile.core.ports.current
import com.magichandy.mobile.core.score.GestureScore
import com.magichandy.mobile.core.score.LayeredScore
import com.magichandy.mobile.core.score.SemanticScore
import com.magichandy.mobile.core.score.TempoScore
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.VibrationMode
import kotlin.time.Duration
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class Decision(
    val score: SemanticScore?,
    val reply: String,
    val next: String,
    val seconds: Int?,
    val vibration: VibrationEnvelope? = null,
    val tempo: TempoScore? = null,
    val air: Int = 0,
    val holdControl: String? = null,
    val returnAfter: Int? = null,
)

/** What a planning request came to. */
internal sealed interface Planned {
    data class Step(val decision: Decision) : Planned

    /** The provider said why it couldn't plan. */
    data class Failed(val failure: ProviderReplyFailure) : Planned

    /** No usable step this time, such as a dropped connection or a reply that didn't validate. */
    data object Missed : Planned

    /** Well-formed or partial output that could not safely select a step. */
    data object Invalid : Planned
}

internal data class PlanFacts(
    val elapsed: Duration,
    val unchanged: Duration,
    val holds: Int,
    val speeds: List<Int>,
    val finish: Duration?,
    val floor: Int,
    val purpose: String,
    val allowHolds: Boolean = false,
    val usualWindow: IntRange? = null,
    val recentPace: JsonArray? = null,
    val recentChecks: List<Pair<Int, Int>> = emptyList(),
    val fittedTrendNote: String? = null,
    val strokePaceNote: String? = null,
    val fullBuildupNote: String? = null,
) {
    fun text() = buildJsonObject {
        put("elapsed_seconds", elapsed.inWholeSeconds)
        usualWindow?.let {
            put(
                "usual_window_seconds",
                JsonArray(listOf(JsonPrimitive(it.first), JsonPrimitive(it.last))),
            )
        }
        recentPace?.let { put("recent_pace_oldest_first", it) }
        if (recentChecks.isNotEmpty())
            put(
                "recent_checks_oldest_first",
                JsonArray(
                    recentChecks.map { (check, ret) ->
                        JsonPrimitive(
                            if (ret > 0) "$check (a change that returned after $ret)" else "$check"
                        )
                    }
                ),
            )
        fittedTrendNote?.let { put("pace_trend_note", it) }
        strokePaceNote?.let { put("stroke_pace_note", it) }
        fullBuildupNote?.let { put("full_buildup_note", it) }
        put("seconds_at_current_phrase", unchanged.inWholeSeconds)
        put("consecutive_holds", holds)
        put("recent_speeds_oldest_first", JsonArray(speeds.map(::JsonPrimitive)))
        put(
            "task",
            when (purpose) {
                "plan" -> "Prepare the next continuous stretch within the saved limits."
                "talk" -> "Decide whether a spoken check-in adds anything. Speech only."
                else -> "Decide whether to check in and whether a motion adjustment fits."
            },
        )
        finish?.let {
            put("finish_target_seconds", it.inWholeSeconds)
            put("remaining_seconds", (it - elapsed).inWholeSeconds.coerceAtLeast(0))
            put(
                "finish_guidance",
                "The strongest stretch belongs as the finish target fills, within the saved limits. Once full it continues until the person changes it. The target is not a Stop or permission to widen limits.",
            )
        }
    }
        .toString()
}

private val autoHoldSchema =
    Json.parseToJsonElement(
            """{"type":"object","additionalProperties":false,"required":["hold"],"properties":{"hold":{"type":"string","enum":["edge","pause"]}}}"""
        )
        .jsonObject

internal suspend fun decide(
    provider: PlanningProvider,
    model: SavedModel,
    context: TurnContext,
    facts: PlanFacts,
    history: List<TextMessage>,
): Planned {
    val tokens = ConversationWindow.forModel(model).contextTokens
    val ordinary =
        ChatContract.compose(
            context,
            history + TextMessage(TextRole.User, facts.text()),
            tokens,
            purpose = if (facts.purpose == "plan" && context.local) "plan-local" else facts.purpose,
            timingFloor = facts.floor,
        ) ?: return Planned.Failed(ProviderReplyFailure(ProviderReplyFailure.Reason.ContextLimit))
    val request =
        if (facts.allowHolds)
            ordinary
                .withChoice(
                    autoHoldSchema,
                    "At the next admitted change you may choose a single moving Edge hold or a still pause instead of the ordinary plan. A still pause requires the person to resume.",
                )
                .withinBudget(tokens) ?: ordinary
        else ordinary
    val boundedPlan = facts.purpose == "plan"
    val repair =
        boundedPlan &&
            context.mode != MotionMode.Tempo &&
            context.running &&
            context.local &&
            context.level != CapabilityLevel.Advanced
    var attempt = request.copy(continuousPlan = boundedPlan)
    repeat(2) { index ->
        currentCoroutineContext().ensureActive()
        val result =
            when (val reply = provider.plan(attempt)) {
                is TextResult.Completed -> reply
                is TextResult.Failed -> return Planned.Failed(reply.error)
                TextResult.Interrupted,
                TextResult.Refused -> return Planned.Missed
            }
        currentCoroutineContext().ensureActive()
        try {
            return parsePlan(result, ordinary, request !== ordinary, context, facts)
        } catch (e: InvalidEdits) {
            if (!repair || index != 0) return Planned.Invalid
            val last = attempt.messages.last()
            val corrected =
                attempt.messages.dropLast(1) + last.copy(text = last.text + "\n" + e.hint)
            attempt =
                attempt.copy(messages = corrected).withinBudget(tokens)?.takeIf {
                    it.messages == corrected
                } ?: return Planned.Invalid
        } catch (_: IllegalArgumentException) {
            return Planned.Invalid
        } catch (_: IllegalStateException) {
            return Planned.Invalid
        } catch (_: NoSuchElementException) {
            return Planned.Invalid
        }
    }
    return Planned.Invalid
}

private class InvalidEdits(val hint: String) : IllegalArgumentException()

private fun parsePlan(
    result: TextResult.Completed,
    ordinary: ModelRequest,
    withHolds: Boolean,
    context: TurnContext,
    facts: PlanFacts,
): Planned {
    val body = modelObject(result.text)
    val raw =
        if (withHolds && "proposal" in body) {
            require(body.size == 1)
            body.getValue("proposal").jsonObject
        } else body
    if (withHolds && autoHoldSchema.accepts(raw))
        return Planned.Step(Decision(null, "", "normal", null, holdControl = raw.word("hold")))
    require(ordinary.schema.accepts(raw, context.local))
    val reply = raw.withoutNullFields().jsonObject
    val score = editedScore(reply, context)
    val vibration = reply.vibration()
    if (!context.running && facts.purpose != "talk" && context.vibrator == "/vibrator-only") {
        if (facts.purpose == "plan" && context.level == CapabilityLevel.Advanced)
            requireNotNull(vibration)
        if (
            vibration != null &&
                (facts.purpose == "plan" ||
                    vibration.mode !in setOf(VibrationMode.Off, VibrationMode.Follow))
        )
            require(vibration.canStartSolo)
    }
    require(score == null || score.speed in context.minimum..context.maximum)
    val speech = reply.word("reply").orEmpty().trim()
    require(speech.length <= 12000)
    val appliedScore =
        score
            ?: context.base.takeIf {
                !context.running && facts.purpose == "plan" && context.mode != MotionMode.Tempo
            }
    val returnAfter =
        reply["return_after_seconds"]?.jsonPrimitive?.intOrNull?.takeIf {
            it in 2..15 &&
                context.running &&
                appliedScore != null &&
                appliedScore != context.current
        }
    return Planned.Step(
        Decision(
            appliedScore,
            speech,
            reply.word("next") ?: "normal",
            reply["next_check_seconds"]?.jsonPrimitive?.intOrNull,
            vibration,
            if (context.mode == MotionMode.Tempo) tempoProposal(reply, context).first else null,
            reply["air_steps"]?.jsonPrimitive?.intOrNull ?: 0,
            returnAfter = returnAfter,
        )
    )
}

private fun editedScore(reply: JsonObject, context: TurnContext): SemanticScore? {
    val raw = reply["edits"] ?: return null
    val fallbackHint =
        when (context.base) {
            is GestureScore ->
                "Correct the motion only. Keep at least 10 points of travel, fit focus width inside the range and use rebounds only with positive focus mix."
            is LayeredScore ->
                "Correct the motion only. Keep at least 10 points of travel. Fit widths within the band. Edit each axis once and avoid conflicting changes."
        }
    try {
        val edits = raw.editGroups()
        if (edits.isEmpty()) return null
        return when (val current = context.base) {
            is LayeredScore -> current.edited(edits)
            is GestureScore ->
                current.edited(edits).also { next ->
                    if (next.rebounds > 0) {
                        if (next.mix <= 0)
                            throw InvalidEdits(
                                "Correct the motion only. Positive rebounds need positive focus mix (1..100), or omit rebounds for full strokes."
                            )
                        if (!next.reboundsAffectTravel())
                            throw InvalidEdits(
                                "Correct the motion only. The proposed rebounds vanish at the 10-point travel floor. Use a wider focus width or higher retained_width_percent, or omit rebounds."
                            )
                    }
                }
        }
    } catch (e: InvalidEdits) {
        throw e
    } catch (e: IllegalArgumentException) {
        val hint =
            if (e.message?.startsWith("Geometry conflict:") == true)
                "Correct the motion only. The named geometry already sets stroke width and range/center layers. Omit conflicting stroke_width, layers or remove_layers fields, or omit geometry for custom edits."
            else fallbackHint
        throw InvalidEdits(hint)
    } catch (_: NoSuchElementException) {
        throw InvalidEdits(fallbackHint)
    }
}
