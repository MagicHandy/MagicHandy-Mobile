// Adapted from internal/chat/edge_turn.go at d8b484be.
package com.magichandy.mobile.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal val holdChoiceSchema =
    Json.parseToJsonElement(
            """{"type":"object","additionalProperties":false,"required":["action","control","reply","note","entry_pace_percent"],"properties":{"action":{"type":"string","enum":["hold_control"]},"control":{"type":"string","enum":["edge","pause","return","keep","clarify","gentler","faster","next"]},"reply":{"type":"string"},"note":{"type":"string"},"entry_pace_percent":{"type":"integer","minimum":0,"maximum":100}}}"""
        )
        .jsonObject

internal data class HoldDecision(
    val control: String,
    val reply: String,
    val note: String,
    val entryPace: Int,
)

internal fun holdDecision(raw: String): TurnAnswer.Hold? {
    val hasControl =
        raw.contains("hold_control") ||
            raw.contains("\"entry_pace_percent\"") ||
            raw.contains("\"control\"")
    if (!hasControl && !raw.contains("\\u")) return null
    val root =
        runCatching { modelObject(raw) }.getOrNull()
            ?: return if (hasControl) TurnAnswer.Hold(null) else null
    fun mentions(value: JsonElement): Boolean =
        when (value) {
            is JsonObject ->
                value["action"] == JsonPrimitive("hold_control") ||
                    "entry_pace_percent" in value ||
                    "control" in value ||
                    value.values.any(::mentions)
            is JsonArray -> value.any(::mentions)
            else -> false
        }
    if (!mentions(root)) return null
    val body =
        if ("proposal" in root) (root["proposal"] as? JsonObject)?.takeIf { root.size == 1 }
        else root
    if (body == null || !holdChoiceSchema.accepts(body)) return TurnAnswer.Hold(null)
    val reply = body.word("reply").orEmpty().trim()
    val note = body.word("note").orEmpty()
    if (reply.isBlank() || reply.utf8Length() > 12000 || note.utf8Length() > 384)
        return TurnAnswer.Hold(null)
    val control = requireNotNull(body.word("control"))
    val pace =
        body.getValue("entry_pace_percent").toString().toIntOrNull() ?: return TurnAnswer.Hold(null)
    if (control != "next" && (note.isNotEmpty() || pace != 0)) return TurnAnswer.Hold(null)
    return TurnAnswer.Hold(HoldDecision(control, reply, note, pace))
}
