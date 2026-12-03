package com.magichandy.mobile.ui.live

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.magichandy.mobile.R
import com.magichandy.mobile.core.api.CommandedPosition
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionHold
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.ui.format.Words
import com.magichandy.mobile.ui.theme.MagicHandyTheme
import kotlin.math.roundToInt
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Only the visible device row follows display frames. The engine never receives a display tick. */
@Composable
internal fun PositionReadout(device: DeviceId, read: (DeviceId) -> CommandedPosition?) {
    val holder = LocalView.current.findViewTreeLifecycleOwner()
    val preview = LocalInspectionMode.current
    val first = remember(device, read) { read(device) }
    var mark by remember(device, read) { mutableStateOf(first?.percentAfter(0)?.roundToInt()) }
    var frozen by remember(device, read) { mutableStateOf(first?.frozen == true) }
    var range by remember(device, read) { mutableStateOf(first?.strokeRange ?: 0..100) }
    LaunchedEffect(device, read, holder, preview) {
        if (preview) return@LaunchedEffect
        holder?.lifecycle?.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val sampled = TimeSource.Monotonic.markNow()
                val window = read(device)
                if (window == null) {
                    mark = null
                    delay(200)
                    continue
                }
                frozen = window.frozen
                range = window.strokeRange
                mark = window.percentAfter(0).roundToInt()
                if (window.frozen || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
                    delay(125)
                    continue
                }
                var elapsed = 0L
                while (elapsed < 125 && isActive) {
                    elapsed = withFrameNanos { sampled.elapsedNow().inWholeMilliseconds }
                    mark = window.percentAfter(elapsed).roundToInt().coerceIn(0, 100)
                }
            }
        }
    }
    val value = mark ?: return
    val colors = MagicHandyTheme.colors
    val dims = MagicHandyTheme.dimens
    Text(
        stringResource(
            if (frozen) R.string.last_commanded_position else R.string.commanded_position,
            Words.percent(Percent(value)),
        ),
        style = MagicHandyTheme.type.small,
    )
    Canvas(Modifier.fillMaxWidth().height(dims.dividerHeight)) {
        val y = size.height / 2
        drawLine(colors.strongLine, Offset(0f, y), Offset(size.width, y), dims.hairline.toPx() * 2)
        drawLine(
            colors.accent.copy(alpha = .6f),
            Offset(size.width * range.first / 100, y),
            Offset(size.width * range.last / 100, y),
            dims.hairline.toPx() * 2,
        )
        val x = size.width * value / 100
        drawLine(colors.accent, Offset(x, 0f), Offset(x, size.height), dims.hairline.toPx() * 2)
    }
}

@Composable
internal fun holdLabel(hold: MotionHold, phase: RunPhase): String {
    if (phase == RunPhase.Paused)
        return stringResource(R.string.resume_hold, Words.percent(hold.holdPace))
    return stringResource(
        when (hold.phase) {
            HoldPhase.Queued -> R.string.hold_queued
            HoldPhase.Slowing -> R.string.hold_slowing
            HoldPhase.Holding ->
                if (hold.source == MotionSource.Autopilot) R.string.hold_automatic
                else R.string.hold_active
            HoldPhase.Returning -> R.string.hold_returning
            HoldPhase.Unavailable -> R.string.hold_unavailable
        }
    )
}
