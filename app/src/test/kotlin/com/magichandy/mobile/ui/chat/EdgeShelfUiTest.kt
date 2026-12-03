package com.magichandy.mobile.ui.chat

import android.app.Application
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.descendants
import com.magichandy.mobile.core.api.ConnectionStatus
import com.magichandy.mobile.core.api.HoldPhase
import com.magichandy.mobile.core.api.Percent
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.StopSource
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.ui.components.AppFrame
import com.magichandy.mobile.ui.preview.SampleStates
import com.magichandy.mobile.ui.preview.chatEdgeSample
import com.magichandy.mobile.ui.theme.MagicHandyTheme
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Drive the production Chat compositor through its accessibility actions, using synthetic state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h738dp-hdpi")
internal class EdgeShelfUiTest {
    private lateinit var activity: ActivityController<ComponentActivity>
    private var state by mutableStateOf(chatEdgeSample)
    private var typing by mutableStateOf(false)
    private val intents = mutableListOf<UserIntent>()
    private val stops = mutableListOf<StopSource>()
    private var openedLive = 0
    private val dispatcher = StandardTestDispatcher()
    private val frameClock = BroadcastFrameClock()
    private val uiContext = dispatcher + frameClock
    private val recomposer = Recomposer(uiContext)
    private var frameTimeNanos = 0L

    @Before
    fun open() {
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        CoroutineScope(uiContext).launch { recomposer.runRecomposeAndApplyChanges() }
        activity.get().setContent(parent = recomposer) {
            MagicHandyTheme(state.app.palette) {
                AppFrame(stopLabel = "Stop", onStop = { stops += it }) {
                    ChatScreen(state, typing, { intents += it }, {}, { openedLive++ }, {}, {})
                }
            }
        }
        frame()
    }

    @After
    fun close() {
        activity.pause().stop().destroy()
        recomposer.cancel()
        dispatcher.scheduler.runCurrent()
    }

    @Test
    fun disclosureAndNudgesStayInChatAndPreserveTheDraft() {
        state =
            state.copy(
                run =
                    state.run.copy(
                        hold = null,
                        phase = RunPhase.Playing,
                        commandedPace = Percent(25),
                    )
            )
        typing = true
        frame()
        assertTrue(
            assertNotNull(editor().config[SemanticsActions.SetText].action)(
                AnnotatedString("Still writing")
            )
        )
        click("Edge")
        assertEquals(listOf<UserIntent>(UserIntent.SetEdge(true)), intents)
        val hold = requireNotNull(chatEdgeSample.run.hold)
        state = state.copy(run = state.run.copy(hold = hold.copy(phase = HoldPhase.Queued)))
        frame()
        assertFalse(enabled("Gentler"))
        assertTrue(enabled("Return to 25%"))
        assertTrue(textExists("Target · currently 25%"))
        state = state.copy(run = chatEdgeSample.run)
        frame()
        click("Gentler")
        click("Faster")
        assertEquals(
            listOf(UserIntent.AdjustHold(true), UserIntent.AdjustHold(false)),
            intents.takeLast(2),
        )
        state = state.copy(run = state.run.copy(adjustingHold = true))
        frame()
        assertTrue(textExists("Asking the planner…"))
        assertFalse(enabled("Faster"))
        click("Holding")
        assertNull(button("Gentler"))
        typing = false
        frame()
        assertNull(button("Faster"))
        click("Return to 25%")
        assertEquals(UserIntent.SetEdge(false), intents.last())
        assertEquals("Still writing", editor().config[SemanticsProperties.EditableText].text)
        assertEquals(0, openedLive)
        state = state.copy(chat = state.chat.copy(title = "A long conversation title ".repeat(8)))
        frame()
        assertTrue(assertNotNull(button("Live")).boundsInRoot.width > 0)
        click("Live")
        assertEquals(1, openedLive)
    }

    @Test
    fun manualReturnSurvivesPlannerLossAndPauseWaitsForConfirmation() {
        state =
            state.copy(
                models =
                    state.models.copy(
                        connections =
                            state.models.connections.map {
                                it.copy(status = ConnectionStatus.Unreachable)
                            }
                    ),
                chat = state.chat.copy(nextHoldNote = "Use 8% next time"),
            )
        frame()
        assertNull(button("Gentler"))
        assertTrue(textExists("Manual hold"))
        assertTrue(enabled("Return to 25%"))
        click("Clear note")
        click("Pause")
        assertEquals(
            listOf<UserIntent>(UserIntent.ClearNextHoldNote, UserIntent.PauseMotion),
            intents,
        )
        state = state.copy(run = state.run.copy(phase = RunPhase.Paused, canResumeMotion = false))
        frame()
        assertFalse(enabled("Pausing…"))
        assertFalse(enabled("Autopilot"))
        assertNull(button("Return to 25%"))
        state = state.copy(run = state.run.copy(canResumeMotion = true))
        frame()
        click("Resume hold at 10%")
        assertEquals(UserIntent.ResumeMotion, intents.last())
        click("Stop")
        assertEquals(listOf(StopSource.AppFooter), stops)
        assertEquals(UserIntent.ResumeMotion, intents.last())
        val returning = requireNotNull(state.run.hold).copy(phase = HoldPhase.Returning)
        state = state.copy(run = state.run.copy(hold = returning))
        frame()
        assertTrue(enabled("Resume"))
        assertNull(button("Resume hold at 10%"))
        state = state.copy(run = state.run.copy(phase = RunPhase.Playing))
        frame()
        assertFalse(enabled("Returning to 25%"))
        assertTrue(enabled("Pause"))
        state =
            state.copy(run = state.run.copy(phase = RunPhase.Idle, hold = null, canEdge = false))
        frame()
        assertNull(button("Return to 25%"))
        assertNull(button("Edge"))
    }

    @Test
    fun adjustmentButtonsStopAtTheDeviceFloorAndReturnPace() {
        val hold = requireNotNull(state.run.hold).copy(minimumPace = Percent(10))
        state = state.copy(run = state.run.copy(hold = hold))
        frame()
        assertFalse(enabled("Gentler"))
        assertTrue(enabled("Faster"))
        state = state.copy(run = state.run.copy(hold = hold.copy(holdPace = hold.returnPace)))
        frame()
        assertTrue(enabled("Gentler"))
        assertFalse(enabled("Faster"))
        assertTrue(enabled("Return to 25%"))
    }

    @Test
    fun afterStopRestartRequiresADismissedReceiptAndAnExplicitPress() {
        state = SampleStates.stopped.copy(stopEpoch = 1)
        frame()
        assertNull(button("Start motion"))
        assertNull(button("Edge"))
        state = state.copy(stopReceipt = null)
        frame()
        assertTrue(intents.isEmpty())
        click("Start motion")
        assertEquals(listOf<UserIntent>(UserIntent.StartMotion), intents)
        assertNull(button("Gentler"))
        assertNull(button("Edge"))
    }

    @Test
    @Config(qualifiers = "w320dp-h395dp-hdpi")
    fun shortTypingViewportOpensCompactAndKeepsStopBelowTheEditor() {
        typing = true
        frame()
        assertNull(button("Gentler"))
        for (label in listOf("Holding", "Pause", "Return to 25%")) assertTrue(
            assertNotNull(button(label), label).boundsInRoot.height > 0,
            label,
        )
        val field = editor().boundsInRoot
        assertTrue(field.height > 0)
        assertTrue(assertNotNull(button("Stop")).boundsInRoot.top >= field.bottom)
        click("Holding")
        assertTrue(enabled("Gentler"))
        assertTrue(enabled("Faster"))
    }

    private val root: ViewRootForTest
        get() =
            (activity.get().window.decorView as ViewGroup)
                .descendants
                .filterIsInstance<ViewRootForTest>()
                .single()

    private fun frame() {
        Snapshot.sendApplyNotifications()
        dispatcher.scheduler.runCurrent()
        frameTimeNanos += 16_000_000L
        frameClock.sendFrame(frameTimeNanos)
        dispatcher.scheduler.runCurrent()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        root.measureAndLayoutForTest()
    }

    private fun nodes(
        node: SemanticsNode = root.semanticsOwner.rootSemanticsNode
    ): Sequence<SemanticsNode> = sequence {
        yield(node)
        for (child in node.children) yieldAll(nodes(child))
    }

    private fun matches(node: SemanticsNode, label: String) =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }

    private fun textExists(label: String) = nodes().any { matches(it, label) }

    private fun editor() = nodes().single { SemanticsActions.SetText in it.config }

    private fun button(label: String) =
        nodes().firstOrNull { matches(it, label) && SemanticsActions.OnClick in it.config }

    private fun enabled(label: String) =
        SemanticsProperties.Disabled !in assertNotNull(button(label), label).config

    private fun click(label: String) {
        assertTrue(enabled(label), label)
        assertTrue(assertNotNull(button(label)).config[SemanticsActions.OnClick].action!!.invoke())
        frame()
    }
}
