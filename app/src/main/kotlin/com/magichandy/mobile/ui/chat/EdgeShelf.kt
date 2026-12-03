package com.magichandy.mobile.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.magichandy.mobile.R
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionHold
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.RunState
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.core.api.hasHoldPlanner
import com.magichandy.mobile.ui.components.AppButton
import com.magichandy.mobile.ui.components.AppIcons
import com.magichandy.mobile.ui.components.ButtonRow
import com.magichandy.mobile.ui.components.DISABLED_ALPHA
import com.magichandy.mobile.ui.format.Words
import com.magichandy.mobile.ui.theme.MagicHandyTheme

/** A hold is global to the run. The disclosure is the only state owned by the shelf. */
@Composable
internal fun EdgeShelf(
    state: AppState,
    hold: MotionHold,
    compact: Boolean,
    onIntent: (UserIntent) -> Unit,
) {
    val run = state.run
    val hasPlanner = state.models.hasHoldPlanner
    val hasAdjustments = hasPlanner && hold.isRequested && run.phase != RunPhase.Paused
    var disclosure by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val expanded = disclosure ?: !compact
    val dim = MagicHandyTheme.dimens
    val colors = MagicHandyTheme.colors
    val shape = MagicHandyTheme.shapes.card
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(colors.chrome)
            .border(dim.hairline, colors.strongLine, shape)
    ) {
        ShelfHeader(
            shelfReadout(run, hold, hasPlanner),
            expanded,
            if (hasAdjustments) ({ disclosure = !expanded }) else null,
        )
        if (hasAdjustments && expanded) {
            ButtonRow(
                listOf(1f, 1f),
                Modifier.fillMaxWidth().padding(start = dim.s, end = dim.s, bottom = dim.s),
                gap = dim.snug,
            ) {
                AdjustmentButton(run, hold, gentler = true, onIntent)
                AdjustmentButton(run, hold, gentler = false, onIntent)
            }
        }
    }
}

@Composable
private fun AdjustmentButton(
    run: RunState,
    hold: MotionHold,
    gentler: Boolean,
    onIntent: (UserIntent) -> Unit,
) {
    val enabled = !run.adjustingHold && hold.allowsAdjustment(gentler, run.limits.topSpeed)
    val dim = MagicHandyTheme.dimens
    AppButton(
        stringResource(if (gentler) R.string.hold_gentler else R.string.hold_faster),
        { onIntent(UserIntent.AdjustHold(gentler)) },
        isEnabled = enabled,
        horizontalPadding = dim.s,
        leading = {
            Icon(
                if (gentler) AppIcons.Minus else AppIcons.Plus,
                null,
                Modifier.size(dim.inlineIcon),
                tint =
                    MagicHandyTheme.colors.accent.copy(alpha = if (enabled) 1f else DISABLED_ALPHA),
            )
        },
    )
}

private data class ShelfReadout(val title: String, val detail: String, val pace: Percent? = null)

@Composable
private fun shelfReadout(run: RunState, hold: MotionHold, hasPlanner: Boolean): ShelfReadout {
    if (run.phase == RunPhase.Paused) {
        return ShelfReadout(
            stringResource(
                if (run.canResumeMotion) R.string.status_paused else R.string.shelf_pausing
            ),
            when {
                !run.canResumeMotion -> stringResource(R.string.shelf_awaiting_device)
                hold.isRequested ->
                    stringResource(R.string.shelf_saved_hold, Words.percent(hold.holdPace))
                else -> stringResource(R.string.shelf_saved_pace, Words.percent(hold.returnPace))
            },
        )
    }
    return when (hold.phase) {
        HoldPhase.Queued ->
            ShelfReadout(
                stringResource(
                    if (hold.departingPace == hold.returnPace) R.string.hold_queued
                    else R.string.shelf_change_queued
                ),
                stringResource(R.string.shelf_target_from, Words.percent(hold.departingPace)),
                hold.holdPace,
            )
        HoldPhase.Slowing ->
            ShelfReadout(
                stringResource(R.string.hold_slowing),
                stringResource(R.string.shelf_target),
                hold.holdPace,
            )
        HoldPhase.Holding ->
            ShelfReadout(
                stringResource(R.string.hold_active),
                stringResource(
                    when {
                        run.adjustingHold -> R.string.hold_adjusting
                        hold.source == MotionSource.Autopilot -> R.string.shelf_auto_source
                        hold.source == MotionSource.Chat -> R.string.shelf_chat_source
                        !hasPlanner -> R.string.shelf_manual_hold
                        else -> R.string.shelf_edge_hold
                    }
                ),
                hold.holdPace,
            )
        HoldPhase.Returning ->
            ShelfReadout(
                stringResource(R.string.shelf_returning),
                stringResource(R.string.shelf_target),
                hold.returnPace,
            )
        HoldPhase.Unavailable ->
            ShelfReadout(
                stringResource(R.string.shelf_unavailable),
                stringResource(R.string.hold_unavailable),
            )
    }
}

@Composable
private fun ShelfHeader(readout: ShelfReadout, expanded: Boolean, toggle: (() -> Unit)?) {
    val dim = MagicHandyTheme.dimens
    val colors = MagicHandyTheme.colors
    val disclosure =
        if (toggle == null) Modifier
        else
            Modifier.clickable(
                role = Role.Button,
                onClickLabel =
                    stringResource(if (expanded) R.string.shelf_hide else R.string.shelf_show),
                onClick = toggle,
            )
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = dim.touch)
            .then(disclosure)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = dim.cozy, vertical = dim.snug),
        horizontalArrangement = Arrangement.spacedBy(dim.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(dim.xxl)
                .clip(MagicHandyTheme.shapes.control)
                .background(colors.accentContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AppIcons.Pulse, null, Modifier.size(dim.actionIcon), tint = colors.accent)
        }
        Column(Modifier.weight(1f)) {
            Text(readout.title, style = MagicHandyTheme.type.bodyStrong)
            Text(readout.detail, style = MagicHandyTheme.type.caption, color = colors.muted)
        }
        readout.pace?.let { Text(Words.percent(it), style = MagicHandyTheme.type.deviceName) }
        if (toggle != null)
            Icon(
                if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown,
                null,
                Modifier.size(dim.inlineIcon),
                tint = colors.muted,
            )
    }
}

/** A next-press note stays with the composer until the core consumes it or the person clears it. */
@Composable
internal fun NextEdgeNote(note: String, onClear: () -> Unit) {
    val dim = MagicHandyTheme.dimens
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dim.s),
    ) {
        Text(
            stringResource(R.string.next_hold_note, note),
            Modifier.weight(1f),
            style = MagicHandyTheme.type.small,
        )
        AppButton(stringResource(R.string.clear_hold_note), onClear, height = dim.compactControl)
    }
}
