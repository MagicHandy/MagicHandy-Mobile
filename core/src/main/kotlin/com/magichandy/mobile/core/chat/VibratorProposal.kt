package com.magichandy.mobile.core.chat

import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DeviceSettings
import com.magichandy.mobile.core.api.DeviceStatus
import com.magichandy.mobile.core.api.RunMembership
import com.magichandy.mobile.core.score.VibrationAccent
import com.magichandy.mobile.core.score.VibrationEnvelope
import com.magichandy.mobile.core.score.VibrationMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

internal fun AppState.vibratorContext(unavailableVibrators: Set<DeviceId> = emptySet()): String {
    val rows =
        devices.devices
            .filter { it.membership is RunMembership.InRun }
            .ifEmpty {
                devices.devices.filter {
                    it.status == DeviceStatus.Connected && it.membership == RunMembership.NextRun
                }
            }
    val hasVibration = rows.any { row ->
        val max = (row.settings as? DeviceSettings.Vibrator)?.maxLevel?.value ?: 0
        max > 0 && row.id !in unavailableVibrators
    }
    if (!hasVibration) return ""
    return if (
        rows.any {
            it.family == DeviceFamily.Handy ||
                it.family == DeviceFamily.AutoblowUltra ||
                it.family == DeviceFamily.LinearActuator
        }
    )
        "/vibrator"
    else "/vibrator-only"
}

internal fun JsonObject.vibration(): VibrationEnvelope? {
    val e = this["vibration"] as? JsonObject
    if (e != null) {
        val mode = VibrationMode.entries.single { it.name.equals(e.word("mode"), true) }
        val steady = e["level_percent"]?.jsonPrimitive?.int
        return VibrationEnvelope(
            mode,
            steady ?: e.getValue("min_percent").jsonPrimitive.int,
            steady ?: e.getValue("max_percent").jsonPrimitive.int,
            if (steady != null) 0.0 else e.getValue("period_seconds").jsonPrimitive.double,
            e["beats"]?.jsonPrimitive?.int ?: 1,
            e["rest_percent"]?.jsonPrimitive?.int ?: 0,
            e["rise_percent"]?.jsonPrimitive?.int ?: 50,
            e.word("accent")?.let { name ->
                VibrationAccent.entries.single { it.name.equals(name, true) }
            } ?: VibrationAccent.Even,
            e["restart"]?.jsonPrimitive?.boolean ?: false,
        )
    }
    val level = (this["vibration_level"] as? JsonPrimitive)?.intOrNull ?: return null
    // Zero is silence in compact Chat. Advanced follow(0,0) inherits the live drive.
    return VibrationEnvelope(
        if (level == 0) VibrationMode.Off else VibrationMode.Follow,
        0,
        level,
        0.0,
    )
}
