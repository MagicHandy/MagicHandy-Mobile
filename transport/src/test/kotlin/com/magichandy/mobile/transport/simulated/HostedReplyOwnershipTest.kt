package com.magichandy.mobile.transport.simulated

import com.magichandy.mobile.core.api.Author
import com.magichandy.mobile.core.api.ChatEntry
import com.magichandy.mobile.core.api.ConnectionId
import com.magichandy.mobile.core.api.ProviderKind
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.core.ports.ModelRequest
import com.magichandy.mobile.core.ports.StructuredProvider
import com.magichandy.mobile.core.ports.TextResult
import com.magichandy.mobile.core.testing.InMemoryModels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

internal class HostedReplyOwnershipTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a ChatGPT reply survives changing a separate planner and is discarded if the chat role moves`() =
        runTest {
            val canned = SimulatedModelProvider(listOf("Ready."), Duration.ZERO)
            var gate = CompletableDeferred<Unit>()
            val localId = ConnectionId("fixture-independent")
            val peer =
                object : StructuredProvider by canned {
                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult {
                        gate.await()
                        return canned.complete(request, preview)
                    }
                }
            val f =
                DebugFixture(this) { d ->
                    val catalog = d.models.state.value
                    val base = catalog.models.values.single()
                    val hosted = base.copy(info = base.info.copy(provider = ProviderKind.ChatGpt))
                    val local = base.copy(info = base.info.copy(id = localId))
                    d.copy(
                        models =
                            InMemoryModels(
                                catalog.copy(
                                    models = mapOf(hosted.info.id to hosted, localId to local)
                                )
                            ),
                        provider = { peer },
                    )
                }
            try {
                f.onboard()
                f.send(UserIntent.NewChat)
                f.send(UserIntent.SendMessage("First question"))
                f.send(UserIntent.SetPlannerConnection(localId))
                gate.complete(Unit)
                runCurrent()
                fun replies() =
                    f.core.state.value.chat.entries.filterIsInstance<ChatEntry.Message>().filter {
                        it.author == Author.Persona
                    }
                assertEquals(1, replies().size)
                gate = CompletableDeferred()
                f.send(UserIntent.SendMessage("Second question"))
                f.send(UserIntent.SetChatConnection(localId))
                gate.complete(Unit)
                runCurrent()
                assertEquals(1, replies().size)
            } finally {
                f.scope.cancel()
            }
        }
}
