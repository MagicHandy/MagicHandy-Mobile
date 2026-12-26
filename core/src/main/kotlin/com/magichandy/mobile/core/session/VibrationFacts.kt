package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.DeviceFamily
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DeviceOutput
import com.magichandy.mobile.core.api.DeviceSettings
import com.magichandy.mobile.core.api.DeviceStatus
import com.magichandy.mobile.core.api.RunMembership
import com.magichandy.mobile.core.motion.EngineState
import com.magichandy.mobile.core.score.VibrationMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Vibrators whose live transport is lost or whose ceiling cannot reach one motor step. */
internal fun EngineState.unavailableVibrators(state: AppState): Set<DeviceId> =
    state.devices.devices
        .filter { row ->
            val max =
                (row.settings as? DeviceSettings.Vibrator)?.maxLevel?.value ?: return@filter false
            val owner = owners[row.id] ?: return@filter false
            owner.linkFault != null || owner.vibrationSteps?.let { it.toLong() * max < 100 } == true
        }
        .mapTo(mutableSetOf()) { it.id }

/** No names, bridge identifiers, endpoints or transcripts are sent with these observations. */
internal fun EngineState.vibrationFacts(state: AppState): JsonObject? {
    val rows =
        state.devices.devices.filter {
            if (members.isEmpty())
                it.status == DeviceStatus.Connected && it.membership == RunMembership.NextRun
            else it.id in members
        }
    val vibrators = rows.filter { row ->
        val max = (row.settings as? DeviceSettings.Vibrator)?.maxLevel?.value ?: 0
        val owner = owners[row.id]
        max > 0 &&
            owner != null &&
            owner.linkFault == null &&
            owner.vibrationSteps?.let { it.toLong() * max >= 100 } != false
    }
    val device =
        vibrators.minByOrNull { owners[it.id]?.coarseVibrationSteps ?: Int.MAX_VALUE }
            ?: return null
    val owner = owners[device.id] ?: return null
    val lane = vibration
    val pattern = lane?.envelope
    val maximum = (device.settings as DeviceSettings.Vibrator).maxLevel.value
    return buildJsonObject {
        put(
            "linear_devices",
            rows.count {
                it.family in
                    setOf(
                        DeviceFamily.Handy,
                        DeviceFamily.AutoblowUltra,
                        DeviceFamily.LinearActuator,
                    )
            },
        )
        put(
            "vibrator",
            buildJsonObject {
                put("selected_count", vibrators.size)
                put("connected_and_selected", true)
                put("level_control", true)
                put("independent_control", true)
                put("follows", "speed")
                put("level_follows_handy", pattern == null || pattern.mode == VibrationMode.Follow)
                put(
                    "level_percent_of_max",
                    if (
                        pattern == null || pattern.mode == VibrationMode.Follow && pattern.high == 0
                    )
                        100
                    else pattern.high,
                )
                put("saved_max_percent", maximum)
                owner.coarseVibrationSteps?.let { put("usable_steps", it.toLong() * maximum / 100) }
                if (pattern != null) {
                    put("mode", pattern.mode.name.lowercase())
                    put("min_percent", pattern.low)
                    if (pattern.cyclic) {
                        put("period_seconds", pattern.periodSeconds)
                        put("beats", pattern.beats)
                        put("rest_percent", pattern.restPercent)
                        put("rise_percent", pattern.risePercent)
                        put("accent", pattern.accent.name.lowercase())
                        owner.coarseVibrationSteps?.let { steps ->
                            val (previewLevels, accentMerged) = pattern.previewCycle(steps, maximum)
                            if (previewLevels > 0) put("cycle_preview_levels", previewLevels)
                            if (accentMerged) put("cycle_accent_may_merge", true)
                        }
                    }
                }
                if (device.id in members) {
                    (owner.feedback?.value as? DeviceOutput.Level)?.let {
                        put("output_percent", it.level.value)
                    }
                    lane?.feedback?.snapshot(device.id)?.let { (steps, flat) ->
                        put("recent_distinct_positive_levels", steps)
                        put("longest_equal_positive_ticks_excluding_rest", flat)
                    }
                }
            },
        )
    }
}
