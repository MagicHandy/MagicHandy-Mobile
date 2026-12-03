package com.magichandy.mobile.transport.handy

import com.magichandy.mobile.core.api.DeviceConnectionFailure
import com.magichandy.mobile.core.api.DeviceConnectionFailure.Reason
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.core.ports.DeviceConnectionException
import com.magichandy.mobile.transport.http.boundedText
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Response

internal const val wrongHandyMode = 100004

internal fun cloudFailure(reason: Reason, http: Int? = null, deviceCode: Int? = null) =
    DeviceConnectionException(DeviceConnectionFailure(reason, http, deviceCode))

/** API v3 reports device errors inside HTTP 200. Response bodies never enter diagnostics. */
internal fun Response.handyReply(): JsonObject {
    if (!isSuccessful) {
        val reason =
            when (code) {
                401,
                403 -> Reason.AccessDenied
                408,
                504 -> Reason.TimedOut
                429 -> Reason.RateLimited
                else -> Reason.ServiceUnavailable
            }
        throw cloudFailure(reason, http = code)
    }
    val text = boundedText(65536)
    if (text.isBlank()) return JsonObject(emptyMap())
    val reply =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw cloudFailure(Reason.InvalidReply)
    for (obj in
        listOfNotNull(reply, reply["result"] as? JsonObject, reply["data"] as? JsonObject)) {
        val error = obj["error"]
        if (error != null && error != JsonNull && error != JsonPrimitive(false)) {
            val device = error as? JsonObject
            val code = (device?.get("code") as? JsonPrimitive)?.intOrNull
            val reason =
                when {
                    code == 1001 || device?.get("connected") == JsonPrimitive(false) ->
                        Reason.Offline
                    code == 1002 -> Reason.TimedOut
                    code == wrongHandyMode -> Reason.DeviceBusy
                    else -> Reason.ServiceUnavailable
                }
            throw cloudFailure(
                reason,
                deviceCode = code?.takeIf { it in setOf(1001, 1002, wrongHandyMode) },
            )
        }
        if (obj["connected"] == JsonPrimitive(false)) throw cloudFailure(Reason.Offline)
        if (listOf("ok", "available", "hsp_available").any { obj[it] == JsonPrimitive(false) })
            throw cloudFailure(Reason.ServiceUnavailable)
    }
    return reply
}

internal fun JsonObject.cloudResult(): JsonObject? =
    if ("result" in this) this["result"] as? JsonObject else this

internal fun JsonObject.explicitAck(): Boolean =
    this["result"] == JsonPrimitive("ok") || this["ok"] == JsonPrimitive(true)

/** Known, consistent state is required. An uninitialized HSP session is not a Stop receipt. */
private fun JsonObject.playbackObjects(): List<JsonObject> {
    val candidates = mutableListOf(this)
    var level = listOf(this)
    repeat(3) {
        level = level.flatMap { obj ->
            listOf(
                    "result",
                    "data",
                    "state",
                    "hsp_state",
                    "hspState",
                    "responseHspStop",
                    "responseHspStateGet",
                )
                .mapNotNull { obj[it] as? JsonObject }
        }
        candidates.addAll(level)
    }
    return candidates
}

private val stateKeys = listOf("playback_state", "play_state", "playState")

private fun JsonObject.refused(): Boolean =
    listOf("ok", "available", "hsp_available", "connected").any {
        this[it] == JsonPrimitive(false)
    } || this["error"]?.let { it != JsonNull && it != JsonPrimitive(false) } == true

internal fun JsonObject.cloudPlayback(): HandyPlayback? {
    var state: HandyPlayback? = null
    for (obj in playbackObjects()) {
        if (obj.refused()) return null
        for (key in stateKeys) {
            if (key !in obj) continue
            val raw = obj[key] as? JsonPrimitive ?: return null
            val next =
                when (raw.content.trim().lowercase()) {
                    "0",
                    "not_initialized" -> HandyPlayback.Uninitialized
                    "1",
                    "playing" -> HandyPlayback.Playing
                    "2",
                    "stopped" -> HandyPlayback.Stopped
                    "3",
                    "paused" -> HandyPlayback.Paused
                    "4",
                    "starving" -> HandyPlayback.Starving
                    else -> return null
                }
            if (state != null && state != next) return null
            state = next
        }
    }
    return state
}

internal fun JsonObject.acknowledges(command: HandyCommand): Boolean {
    val state = cloudPlayback()
    if (state == null && playbackObjects().any { it.refused() || stateKeys.any(it::containsKey) })
        return false
    if (
        command is HandyCommand.Add &&
            playbackObjects().any { "tail_point_stream_index" in it } &&
            longField("tail_point_stream_index") != command.tail
    )
        return false
    if (state?.rejects(command) == true) return false
    if (command !is HandyCommand.Stroke) return explicitAck() || state != null
    val result = cloudResult()
    if (result == null || ("min" !in result && "max" !in result)) return explicitAck()
    val min = (result["min"] as? JsonPrimitive)?.doubleOrNull ?: return false
    val max = (result["max"] as? JsonPrimitive)?.doubleOrNull ?: return false
    return min in 0.0..1.0 &&
        max in min..1.0 &&
        kotlin.math.abs(100 * min - command.low) < 0.01 &&
        kotlin.math.abs(100 * max - command.high) < 0.01
}

internal fun HandyPlayback.faultKind(): MotionFaultKind? =
    when (this) {
        HandyPlayback.Playing -> null
        HandyPlayback.Paused -> MotionFaultKind.DevicePaused
        HandyPlayback.Stopped -> MotionFaultKind.DeviceStopped
        HandyPlayback.Uninitialized -> MotionFaultKind.DeviceUnavailable
        HandyPlayback.Starving -> MotionFaultKind.Starved
    }

/** Exact integral fields only. A partial or uncorrelated reply never authorizes another append. */
internal fun JsonObject.longField(name: String): Long? {
    var found: Long? = null
    for (node in playbackObjects()) {
        if (name !in node) continue
        val number =
            (node[name] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
                ?: return null
        if (found != null && found != number) return null
        found = number
    }
    return found
}
