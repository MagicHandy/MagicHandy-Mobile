package com.magichandy.mobile.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.magichandy.mobile.R
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.AutopilotStatus
import com.magichandy.mobile.core.api.DeviceStatus
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionHold
import com.magichandy.mobile.core.api.MotionMode
import com.magichandy.mobile.core.api.RunMembership
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.ui.components.AppButton
import com.magichandy.mobile.ui.components.ButtonKind
import com.magichandy.mobile.ui.components.ButtonRow
import com.magichandy.mobile.ui.components.DotTone
import com.magichandy.mobile.ui.components.StatusDot
import com.magichandy.mobile.ui.format.Words
import com.magichandy.mobile.ui.theme.MagicHandyTheme

internal val AppState.chatHold: MotionHold?
    get() = run.hold?.takeIf { run.phase != RunPhase.Idle && run.canEdge && motionFault == null }

/** Edge is an in-place change to a running session. After Stop, starting is a separate action. */
@Composable
internal fun ChatMotionControls(
    state: AppState,
    isTyping: Boolean,
    compactShelf: Boolean,
    onIntent: (UserIntent) -> Unit,
    onOpenLive: () -> Unit,
) {
    val hold = state.chatHold
    val run = state.run
    when {
        hold != null ->
            key(state.stopEpoch, state.chat.chatId?.value) {
                EdgeShelf(state, hold, compactShelf, onIntent)
            }
        isTyping && run.phase == RunPhase.Playing && run.canEdge && state.motionFault == null ->
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MagicHandyTheme.dimens.snug),
            ) {
                NowPlayingStrip(state, onOpenLive, Modifier.weight(1f))
                AppButton(
                    stringResource(R.string.deck_edge),
                    { onIntent(UserIntent.SetEdge(true)) },
                )
            }
        else -> NowPlayingStrip(state, onOpenLive)
    }
    state.chat.nextHoldNote?.let { NextEdgeNote(it) { onIntent(UserIntent.ClearNextHoldNote) } }
    val live = run.phase != RunPhase.Idle || state.autopilot.status != AutopilotStatus.Off
    if (live && (!isTyping || hold != null)) DeckActions(state, hold, !isTyping, onIntent)
    else if (!isTyping && state.canRestartMotion())
        AppButton(
            stringResource(R.string.live_start_motion),
            { onIntent(UserIntent.StartMotion) },
            Modifier.fillMaxWidth(),
            kind = ButtonKind.Start,
        )
}

private fun AppState.canRestartMotion(): Boolean =
    run.phase == RunPhase.Idle &&
        stopEpoch > 0 &&
        motionFault == null &&
        interruptedRun == null &&
        stopReceipt == null &&
        settings.motionMode != MotionMode.Off &&
        run.limits.topSpeed.value > 0 &&
        devices.devices.any {
            it.membership == RunMembership.NextRun && it.status == DeviceStatus.Connected
        }

@Composable
private fun DeckActions(
    state: AppState,
    hold: MotionHold?,
    showAutopilot: Boolean,
    onIntent: (UserIntent) -> Unit,
) {
    val run = state.run
    val paused = run.phase == RunPhase.Paused
    val returning = hold?.phase == HoldPhase.Returning
    val requested = hold?.isRequested ?: (run.phase == RunPhase.Edging)
    val showEdge = run.canEdge && (!paused || hold == null)
    val buttonPadding = if (hold != null) MagicHandyTheme.dimens.s else MagicHandyTheme.dimens.roomy
    val weights = buildList {
        if (showAutopilot) add(if (hold != null) 1f else 1.4f)
        add(if (paused && requested) 1.8f else if (hold != null) .75f else 1f)
        if (showEdge) add(if (hold != null) 1.5f else 1f)
    }
    ButtonRow(
        weights,
        Modifier.fillMaxWidth(),
        gap = MagicHandyTheme.dimens.snug,
        wrapLabels = !showAutopilot && hold != null,
    ) {
        if (showAutopilot)
            AutopilotButton(state.autopilot.status, hold == null || !paused, onIntent)
        AppButton(
            when {
                paused && !run.canResumeMotion && hold != null ->
                    stringResource(R.string.shelf_pausing)
                paused && hold?.isRequested == true ->
                    stringResource(R.string.resume_hold, Words.percent(hold.holdPace))
                else -> stringResource(if (paused) R.string.deck_resume else R.string.deck_pause)
            },
            { onIntent(if (paused) UserIntent.ResumeMotion else UserIntent.PauseMotion) },
            isEnabled = run.phase != RunPhase.Idle && (!paused || run.canResumeMotion),
            horizontalPadding = buttonPadding,
        )
        if (showEdge)
            AppButton(
                when {
                    returning ->
                        stringResource(R.string.shelf_returning_to, Words.percent(hold.returnPace))
                    requested && hold != null ->
                        stringResource(R.string.return_pace, Words.percent(hold.returnPace))
                    else -> stringResource(R.string.deck_edge)
                },
                { onIntent(UserIntent.SetEdge(!requested)) },
                kind = if (requested) ButtonKind.Selected else ButtonKind.Outline,
                isEnabled = !paused && !returning && (run.phase == RunPhase.Playing || requested),
                horizontalPadding = buttonPadding,
            )
    }
}

@Composable
private fun AutopilotButton(
    status: AutopilotStatus,
    enabled: Boolean,
    onIntent: (UserIntent) -> Unit,
) {
    AppButton(
        stringResource(R.string.deck_autopilot),
        {
            onIntent(
                when (status) {
                    AutopilotStatus.Off -> UserIntent.StartAutopilot
                    AutopilotStatus.Paused -> UserIntent.ResumeAutopilot
                    AutopilotStatus.Active,
                    AutopilotStatus.Held -> UserIntent.TurnOffAutopilot
                }
            )
        },
        kind = if (status == AutopilotStatus.Off) ButtonKind.Outline else ButtonKind.Selected,
        isEnabled = enabled,
        leading = if (status == AutopilotStatus.Active) ({ StatusDot(DotTone.Accent) }) else null,
        modifier = Modifier.semantics { selected = status != AutopilotStatus.Off },
    )
}
