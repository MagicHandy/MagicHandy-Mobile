package com.magichandy.mobile.ui.preview

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.Author
import com.magichandy.mobile.core.api.AutopilotStatus
import com.magichandy.mobile.core.api.ChatEntry
import com.magichandy.mobile.core.api.DeviceOutput
import com.magichandy.mobile.core.api.EntryId
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.MotionHold
import com.magichandy.mobile.core.api.MotionSource
import com.magichandy.mobile.core.api.Palette
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.api.ReplyState
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.ui.AppContent
import com.magichandy.mobile.ui.chat.ChatScreen
import com.magichandy.mobile.ui.theme.MagicHandyTheme
import kotlin.time.Instant

internal val chatEdgeSample: AppState =
    SampleStates.playing.let { s ->
        val time = Instant.parse("2026-12-03T21:41:00Z")
        s.copy(
            chat =
                s.chat.copy(
                    entries =
                        listOf(
                            ChatEntry.Message(
                                EntryId("edge-press"),
                                time,
                                Author.You,
                                "I’m going to use Edge for a little while.",
                                null,
                            ),
                            ChatEntry.Message(
                                EntryId("edge-reply"),
                                time,
                                Author.Persona,
                                "Take your time. I’m here.",
                                null,
                            ),
                        ),
                    reply = ReplyState.Idle,
                ),
            devices =
                s.devices.copy(
                    devices =
                        listOf(
                            SampleDevices.handy.copy(
                                output =
                                    DeviceOutput.Stroke(Percent(10), null, Percent(15), Percent(85))
                            )
                        )
                ),
            autopilot = s.autopilot.copy(status = AutopilotStatus.Off, nextChangeIn = null),
            run =
                s.run.copy(
                    phase = RunPhase.Edging,
                    source = MotionSource.You,
                    commandedPace = Percent(10),
                    hold =
                        MotionHold(HoldPhase.Holding, Percent(25), Percent(10), MotionSource.You),
                ),
        )
    }

@Preview(widthDp = 390, heightDp = 738)
@Composable
private fun ChatEdgeShelf(@PreviewParameter(PaletteProvider::class) palette: Palette) {
    MagicHandyTheme(palette) { AppContent(chatEdgeSample, onIntent = {}, onStop = {}) }
}

/** IME-reduced content area, with the same footer used above the real keyboard. */
@Preview(widthDp = 320, heightDp = 395, fontScale = 2f)
@Composable
private fun ChatEdgeTypingLarge() {
    InFrame(Palette.HighContrast) {
        ChatScreen(
            chatEdgeSample,
            isTyping = true,
            onIntent = {},
            onOpenChats = {},
            onOpenLive = {},
            onOpenDevices = {},
            onOpenSettings = {},
        )
    }
}
