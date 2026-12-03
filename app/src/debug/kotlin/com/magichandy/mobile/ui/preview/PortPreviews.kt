package com.magichandy.mobile.ui.preview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import com.magichandy.mobile.core.api.Author
import com.magichandy.mobile.core.api.ChatEntry
import com.magichandy.mobile.core.api.CommandedPosition
import com.magichandy.mobile.core.api.ConnectionKind
import com.magichandy.mobile.core.api.DeviceOutput
import com.magichandy.mobile.core.api.DeviceStatus
import com.magichandy.mobile.core.api.EntryId
import com.magichandy.mobile.core.api.HistoryEvidence
import com.magichandy.mobile.core.api.HistoryOutcome
import com.magichandy.mobile.core.api.HistoryQuote
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionFault
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.core.api.MotionHold
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.Palette
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.api.PositionCommand
import com.magichandy.mobile.core.api.ReplyState
import com.magichandy.mobile.core.api.RunMembership
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.ui.AppContent
import com.magichandy.mobile.ui.live.LiveScreen
import com.magichandy.mobile.ui.live.MotionFaultScreen
import com.magichandy.mobile.ui.theme.MagicHandyTheme
import kotlin.time.Instant

private val time = Instant.parse("2026-12-03T21:41:00Z")
private val cloudFault =
    MotionFault(time, MotionFaultKind.Starved, listOf(ConnectionKind.HandyCloud), 1, 1, 0, 0)

@Preview(widthDp = 390, heightDp = 844)
@Composable
private fun CloudInterruption(@PreviewParameter(PaletteProvider::class) palette: Palette) {
    val base = SampleStates.idle
    val s =
        base.copy(
            motionFault = cloudFault,
            lastMotionFault = cloudFault,
            devices =
                base.devices.copy(
                    devices =
                        base.devices.devices.map {
                            it.copy(
                                status = DeviceStatus.Connected,
                                membership = RunMembership.NextRun,
                                output = null,
                            )
                        }
                ),
        )
    MagicHandyTheme(palette) { AppContent(s, onIntent = {}, onStop = {}) }
}

@Preview(widthDp = 390, heightDp = 844)
@Composable
private fun LastMotionFault(@PreviewParameter(PaletteProvider::class) palette: Palette) =
    InFrame(palette) { MotionFaultScreen(cloudFault) {} }

@Preview(widthDp = 390, heightDp = 844, fontScale = 2f)
@Composable
private fun UnconfirmedFaultLargeText() =
    InFrame(Palette.SteelAzure) {
        MotionFaultScreen(cloudFault.copy(confirmed = 0, unconfirmed = 1)) {}
    }

@Preview(widthDp = 390, heightDp = 844)
@Composable
private fun LiveMovingHold(@PreviewParameter(PaletteProvider::class) palette: Palette) {
    val s = SampleStates.playing
    val hold = MotionHold(HoldPhase.Holding, Percent(25), Percent(10), MotionSource.You)
    val rows =
        s.devices.devices.map { row ->
            val stroke = row.output as? DeviceOutput.Stroke
            if (stroke == null) row
            else row.copy(output = stroke.copy(pace = Percent(10), requestedPace = null))
        }
    val ready =
        s.copy(
            run = s.run.copy(phase = RunPhase.Edging, commandedPace = Percent(10), hold = hold),
            devices = s.devices.copy(devices = rows),
        )
    InFrame(palette) {
        CompositionLocalProvider(LocalInspectionMode provides true) {
            LiveScreen(
                ready,
                {},
                { _, _, _ -> },
                {},
                {},
                position = {
                    CommandedPosition(
                        100,
                        listOf(
                            PositionCommand(0, 55.0, 15, 85),
                            PositionCommand(200, 61.0, 15, 85),
                        ),
                        false,
                    )
                },
            )
        }
    }
}

@Preview(widthDp = 390, heightDp = 844)
@Composable
private fun SavedChatRecall(@PreviewParameter(PaletteProvider::class) palette: Palette) {
    val s = SampleStates.playing
    val sources =
        listOf(
            HistoryQuote(EntryId("first"), time, "25%", "Start at 25%."),
            HistoryQuote(EntryId("later"), time, "35%", "Make that 35%."),
        )
    val rows =
        listOf(
            ChatEntry.Message(
                EntryId("question"),
                time,
                Author.You,
                "What were my first two paces?",
                null,
            ),
            ChatEntry.Message(
                EntryId("answer"),
                time,
                Author.Persona,
                "“25%” · “35%”",
                null,
                history = HistoryEvidence(HistoryOutcome.Verified, sources),
            ),
        )
    MagicHandyTheme(palette) {
        AppContent(
            s.copy(chat = s.chat.copy(entries = rows, reply = ReplyState.Idle)),
            onIntent = {},
            onStop = {},
        )
    }
}
