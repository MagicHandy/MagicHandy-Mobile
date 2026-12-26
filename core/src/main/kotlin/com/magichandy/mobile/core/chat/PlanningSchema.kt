// Desktop v1.4.0, hosted_layered_schema.go and ADR 0078. Preserve the captured base contracts.
package com.magichandy.mobile.core.chat

import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.score.LayeredScore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private fun schema(raw: String) = Json.parseToJsonElement(raw).jsonObject

private fun choice(vararg branches: JsonElement) =
    JsonObject(mapOf("anyOf" to JsonArray(branches.toList())))

private fun record(vararg fields: Pair<String, JsonElement>) =
    JsonObject(
        mapOf(
            "type" to JsonPrimitive("object"),
            "additionalProperties" to JsonPrimitive(false),
            "required" to JsonArray(fields.map { JsonPrimitive(it.first) }),
            "properties" to JsonObject(fields.toMap()),
        )
    )

private val none = schema("""{"type":"null"}""")
private val level = schema("""{"type":"integer","minimum":0,"maximum":100}""")
private val zero = schema("""{"type":"integer","enum":[0]}""")
private val noPeriod = schema("""{"type":"number","minimum":0,"maximum":0}""")
private val cyclic =
    arrayOf(
        "mode" to schema("""{"type":"string","enum":["wave","pulse"]}"""),
        "min_percent" to level,
        "max_percent" to level,
        "period_seconds" to schema("""{"type":"number","minimum":0.5,"maximum":30}"""),
    )
private val steady = "mode" to schema("""{"type":"string","enum":["steady"]}""")
private val patterns =
    listOf(
        record(
            "mode" to schema("""{"type":"string","enum":["follow"]}"""),
            "min_percent" to level,
            "max_percent" to level,
            "period_seconds" to noPeriod,
        ),
        record(steady, "level_percent" to level),
        record(
            steady,
            "min_percent" to level,
            "max_percent" to level,
            "period_seconds" to noPeriod,
        ),
        record(*cyclic),
        record(
            *cyclic,
            "beats" to choice(none, schema("""{"type":"integer","minimum":1,"maximum":6}""")),
            "rest_percent" to
                choice(none, schema("""{"type":"integer","minimum":0,"maximum":75}""")),
            "rise_percent" to
                choice(none, schema("""{"type":"integer","minimum":20,"maximum":80}""")),
            "accent" to
                choice(
                    none,
                    schema("""{"type":"string","enum":["even","first","build","fade"]}"""),
                ),
            "restart" to choice(none, schema("""{"type":"boolean"}""")),
        ),
    )
private val silence =
    record(
        "mode" to schema("""{"type":"string","enum":["off"]}"""),
        "min_percent" to zero,
        "max_percent" to zero,
        "period_seconds" to noPeriod,
    )

internal data class PlanningSchema(
    val phrases: Boolean,
    val solo: Boolean,
    val directional: Boolean,
    val advancedPlan: Boolean,
    val briefChanges: Boolean,
    val advancedLayeredPlan: Boolean,
    val compactGroups: Boolean,
) {
    companion object {
        fun forTurn(c: TurnContext, purpose: String?): PlanningSchema {
            val advanced = c.level == CapabilityLevel.Advanced
            val active = c.mode == MotionMode.Layered || c.mode == MotionMode.Simple
            val plan = purpose == "plan" || purpose == "plan-local"
            val advancedPlan = advanced && active && plan
            val soloVibrator = c.vibrator == "/vibrator-only"
            return PlanningSchema(
                phrases =
                    advanced && active && c.vibrator.isNotEmpty() && !c.paused && purpose != "talk",
                solo = !c.running && soloVibrator,
                directional =
                    advanced &&
                        c.mode == MotionMode.Layered &&
                        c.current is LayeredScore &&
                        c.running &&
                        !c.paused &&
                        !c.local &&
                        !c.autopilot &&
                        purpose == null &&
                        c.language.tag() == "en",
                advancedPlan = advancedPlan,
                briefChanges = advancedPlan && !soloVibrator,
                advancedLayeredPlan = advancedPlan && c.mode == MotionMode.Layered && !soloVibrator,
                compactGroups = !advanced && c.local && c.mode == MotionMode.Layered && plan,
            )
        }
    }

    fun guidance(): String = buildString {
        if (phrases) {
            append(
                "\nFor steady use level_percent or matching endpoints. Wave and pulse may add beats (1-6), rest_percent (0-75 at minimum), rise_percent (20-80), accent (even, first, build, fade), restart (true only on request). Use null for defaults. Each beat needs at least 0.5 s after rest. Accents need multiple beats. If cycle_preview_levels is 1 or cycle_accent_may_merge is true and variation is free, widen the band or simplify grouping without raising Max. Respect requested levels, counts and fixed patterns even if motor steps repeat."
            )
            if (solo && advancedPlan)
                append(
                    " Start with a playable vibration. Use a positive peak or follow moving output. Do not omit vibration."
                )
        }
        if (directional)
            append(
                "\nFor exact speed use speed_only. For faster travel with little headroom, directional_speed may raise an unrestricted slower leg. Use speed_percent with op set and both absolute directional_pace rates. Preserve explicit timing, counts, reach, pattern and limits."
            )
        if (compactGroups)
            append(
                "\nUse one edits object, or split disjoint controls and change_by fields across groups. Avoid duplicate or conflicting edits."
            )
        if (advancedPlan) {
            append(
                "\nChoose next_check_seconds from 2 to 300 after application. Treat the usual frequency window as a preference. A hold keeps the current pattern."
            )
            if (briefChanges)
                append(
                    " Also return \"return_after_seconds\": 0 keeps this change until your next decision; 2 to 15 plays it briefly, then what is playing now comes back by itself for the rest of next_check_seconds (a quick accent, burst, or dip that climbs back). Use it when the moment suits, not as a routine."
                )
            if (advancedLayeredPlan)
                append(
                    " Judge changes by mean travel: when recent_pace_oldest_first is present, compare setting against fitted_mean travel, treat a requested increase as the pace to come back to (a dip that climbs again is natural, a slow drift down is not), and avoid compounding slowdowns. pace_variation_percent breathes around the speed without lowering its average. For a smooth wave of longer and shorter strokes use manual, unequal stroke_width bounds and {\"layers\":{\"range\":{\"op\":\"edit\",\"value\":{\"shape\":\"wave\",\"amount_percent\":100}}}}."
                )
        }
    }

    fun apply(root: JsonObject): JsonObject {
        if (!phrases && !directional && !advancedPlan && !compactGroups) return root
        return branch(root)
    }

    // Descend only through proposal alternatives. Stop-only alternatives keep their null schema.
    private fun branch(node: JsonObject): JsonObject {
        val props = node["properties"] as? JsonObject
        if (props == null)
            return JsonObject(
                node.mapValues { (key, v) ->
                    if ((key == "anyOf" || key == "oneOf") && v is JsonArray)
                        JsonArray(v.map { branch(it.jsonObject) })
                    else v
                }
            )
        val updated = props.toMutableMap()
        var required = (node["required"] as? JsonArray)?.toMutableList()
        props["proposal"]?.let { updated["proposal"] = branch(it.jsonObject) }
        val vibration = props["vibration"] as? JsonObject
        if (phrases && vibration != null && vibration["type"] != JsonPrimitive("null")) {
            // A combined Chat start has a required object instead of a nullable union.
            // Only a linked start can silence the companion while starting another device.
            val requiredObject = vibration["type"] == JsonPrimitive("object")
            updated["vibration"] =
                when {
                    solo && (advancedPlan || requiredObject) -> choice(*patterns.toTypedArray())
                    requiredObject -> choice(silence, *patterns.toTypedArray())
                    else -> choice(none, silence, *patterns.toTypedArray())
                }
        }
        val edits = props["edits"] as? JsonObject
        if (edits != null) {
            if (advancedPlan) {
                updated["next_check_seconds"] =
                    schema("""{"type":"integer","minimum":2,"maximum":300}""")
                val key = JsonPrimitive("next_check_seconds")
                if (required == null) required = mutableListOf(key)
                else if (key !in required) required.add(key)
            }
            if (briefChanges) {
                updated["return_after_seconds"] =
                    schema("""{"type":"integer","minimum":0,"maximum":15}""")
                val key = JsonPrimitive("return_after_seconds")
                if (required == null) required = mutableListOf(key)
                else if (key !in required) required.add(key)
            }
            if (directional) updated["edits"] = edits.withDirection()
            if (compactGroups && "controls" in edits["properties"]?.jsonObject.orEmpty()) {
                // Only split numeric groups need this alternative. Duplicating the whole
                // score schema would consume the correction budget on a 16k local model.
                val fields =
                    edits.getValue("properties").jsonObject.filterKeys {
                        it == "controls" || it == "change_by"
                    }
                val group =
                    JsonObject(
                        edits +
                            mapOf(
                                "properties" to JsonObject(fields),
                                "required" to JsonArray(emptyList()),
                            )
                    )
                updated["edits"] =
                    choice(
                        edits,
                        JsonObject(
                            mapOf(
                                "type" to JsonPrimitive("array"),
                                "items" to group,
                                "maxItems" to JsonPrimitive(8),
                            )
                        ),
                    )
            }
        }
        val extra = buildMap {
            put("properties", JsonObject(updated))
            required?.let { put("required", JsonArray(it)) }
        }
        return JsonObject(node + extra)
    }
}

private fun JsonObject.withDirection(): JsonObject {
    val choices = this["anyOf"] as? JsonArray ?: return this
    val speed =
        choices
            .mapNotNull { it.jsonObject["properties"]?.jsonObject }
            .firstOrNull {
                it["composition"]?.jsonObject?.get("const") == JsonPrimitive("speed_only")
            } ?: return this
    val ops = speed.getValue("speed_percent").jsonObject.getValue("anyOf") as JsonArray
    val set = ops.single {
        it.jsonObject.getValue("properties").jsonObject.getValue("op").jsonObject["const"] ==
            JsonPrimitive("set")
    }
    val rate = schema("""{"type":"integer","minimum":1,"maximum":100}""")
    val direction =
        record(
            "composition" to schema("""{"type":"string","const":"directional_speed"}"""),
            "speed_percent" to set,
            "directional_pace" to record("up_rate_percent" to rate, "down_rate_percent" to rate),
        )
    return JsonObject(mapOf("anyOf" to JsonArray(choices + direction)))
}
