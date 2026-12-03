// Adapted from internal/chat/edge_history.go at d8b484be.
package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.ChatId
import com.magichandy.mobile.core.api.EntryId
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.motion.MotionEngine
import com.magichandy.mobile.core.motion.WorkKind
import com.magichandy.mobile.core.ports.DiagnosticKind
import com.magichandy.mobile.core.ports.DiagnosticReporter
import com.magichandy.mobile.core.ports.Epoch
import com.magichandy.mobile.core.ports.HoldAdjustment
import com.magichandy.mobile.core.ports.HoldObservation
import com.magichandy.mobile.core.ports.SavedModel
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Human observations, scoped to the selected conversation and the accepted control revision. */
internal class EdgeFeedback(
    private val d: CoreDependencies,
    private val engine: MotionEngine,
    private val ui: MutableStateFlow<AppState>,
) {
    internal data class Note(val epoch: Epoch, val chat: ChatId, val text: String, val pace: Int)

    private var next: Note? = null

    fun note(epoch: Epoch, chat: ChatId, text: String, pace: Int) {
        if (engine.epoch != epoch || ui.value.chat.chatId != chat) return
        next = Note(epoch, chat, text, pace)
        ui.update { it.copy(chat = it.chat.copy(nextHoldNote = text)) }
    }

    fun clear() {
        next = null
        ui.update { it.copy(chat = it.chat.copy(nextHoldNote = null)) }
    }

    fun chatChanged() {
        if (next?.chat != ui.value.chat.chatId || next?.epoch != engine.epoch) clear()
    }

    fun pending(epoch: Epoch, chat: ChatId?) = next?.takeIf { it.epoch == epoch && it.chat == chat }

    fun observed(epoch: Epoch, still: Boolean, revision: Long, pace: Int) {
        val active = ui.value.chat
        val chat = active.chatId ?: return
        val anchor = active.entries.lastOrNull()?.id
        val note = next
        engine.launchWork(epoch, WorkKind.Planner, d.dispatchers.session) {
            val accepted =
                engine.state.first { s ->
                    s.epoch != epoch ||
                        s.edgeRevision != revision ||
                        if (still) s.canResume || s.members.isEmpty()
                        else
                            s.hold?.phase in setOf(HoldPhase.Holding, HoldPhase.Unavailable) ||
                                !s.edgeRequested
                }
            if (
                accepted.epoch != epoch ||
                    accepted.edgeRevision != revision ||
                    (if (still) !accepted.canResume else accepted.hold?.phase != HoldPhase.Holding)
            )
                return@launchWork
            if (!still && next === note && note?.chat == chat) clear()
            try {
                d.chats.updateHoldFeedback(
                    chat,
                    { engine.epoch == epoch && ui.value.chat.chatId == chat },
                ) {
                    it.observed(HoldObservation(anchor, pace, still))
                }
            } catch (_: IOException) {
                DiagnosticReporter.record(DiagnosticKind.StoreUnavailable)
            }
        }
    }

    fun applied(epoch: Epoch, chat: ChatId, revision: Long, adjustment: HoldAdjustment) {
        engine.launchWork(epoch, WorkKind.Planner, d.dispatchers.session) {
            val s =
                engine.state.first {
                    it.epoch != epoch ||
                        it.edgeRevision != revision ||
                        !it.edgeRequested ||
                        it.hold?.phase == HoldPhase.Holding ||
                        it.pausedPosition != null
                }
            if (
                s.epoch != epoch ||
                    s.edgeRevision != revision ||
                    s.hold?.phase != HoldPhase.Holding ||
                    s.pausedPosition != null
            )
                return@launchWork
            try {
                d.chats.updateHoldFeedback(
                    chat,
                    { engine.epoch == epoch && ui.value.chat.chatId == chat },
                ) {
                    it.adjusted(adjustment)
                }
            } catch (_: IOException) {
                DiagnosticReporter.record(DiagnosticKind.StoreUnavailable)
            }
        }
    }

    suspend fun context(
        chat: ChatId,
        model: SavedModel,
        native: Boolean,
        note: String?,
        through: EntryId?,
    ): String {
        if (model.info.capability != CapabilityLevel.Advanced || !model.info.isReasoningOn)
            return ""
        val feedback =
            try {
                d.chats.holdFeedback(chat)
            } catch (_: IOException) {
                return ""
            }
        val shared = d.models.state.value.chat == model.info.id
        val previous =
            feedback.observations.lastOrNull { !it.still } ?: feedback.observations.lastOrNull()
        val remarks =
            if (shared && previous != null && through != null)
                d.chats.holdRemarks(chat, previous.preceding, through)
            else emptyList()
        return buildJsonObject {
            put(
                "applied_adjustments",
                JsonArray(
                    feedback.adjustments
                        .filter { it.nativeTempo == native }
                        .map {
                            buildJsonObject {
                                put("from", it.from)
                                put("to", it.to)
                            }
                        }
                ),
            )
            put(
                "observations",
                JsonArray(
                    feedback.observations.map {
                        buildJsonObject {
                            put("still", it.still)
                            put("pace", it.pace)
                        }
                    }
                ),
            )
            if (shared) {
                put("remarks", JsonArray(remarks.map { JsonPrimitive(it.text) }))
                note?.let { put("next_human_press", it) }
            }
        }
            .toString()
    }
}
