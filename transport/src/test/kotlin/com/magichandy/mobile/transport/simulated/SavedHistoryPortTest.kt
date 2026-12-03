package com.magichandy.mobile.transport.simulated

import com.magichandy.mobile.core.api.Author
import com.magichandy.mobile.core.api.CapabilityLevel
import com.magichandy.mobile.core.api.ChatEntry
import com.magichandy.mobile.core.api.ChatId
import com.magichandy.mobile.core.api.ChatSummary
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.EntryId
import com.magichandy.mobile.core.api.HistoryOutcome
import com.magichandy.mobile.core.api.PersonaId
import com.magichandy.mobile.core.api.ProviderKind
import com.magichandy.mobile.core.api.RunPhase
import com.magichandy.mobile.core.api.StopSource
import com.magichandy.mobile.core.api.UserIntent
import com.magichandy.mobile.core.ports.ModelRequest
import com.magichandy.mobile.core.ports.StructuredProvider
import com.magichandy.mobile.core.ports.TextMessage
import com.magichandy.mobile.core.ports.TextResult
import com.magichandy.mobile.core.testing.InMemoryModels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal class SavedHistoryPortTest {
    @Test
    fun `hosted lookup cites the middle of the admitted chat and malformed reads never enter motion repair`() =
        runTest {
            var choice = "matching"
            var calls = 0
            var evidenceCalls = 0
            val provider =
                object : StructuredProvider {
                    override suspend fun stream(
                        messages: List<TextMessage>,
                        preview: (String) -> Unit,
                    ): TextResult = error("structured only")

                    override suspend fun complete(
                        request: ModelRequest,
                        preview: (String) -> Unit,
                    ): TextResult {
                        calls++
                        if (request.name == "saved_history_evidence") {
                            evidenceCalls++
                            if (choice == "unavailable") return TextResult.Interrupted
                            val payload = request.messages.last().text
                            assertTrue("juniper" in payload)
                            assertFalse("other-secret" in payload)
                            assertFalse("assistant-only" in payload)
                            val quote = if (choice == "forged") "Juniper 91%" else "juniper"
                            return TextResult.Completed(
                                """{"citations":[{"fact":1,"row":1,"quote":"$quote"}]}"""
                            )
                        }
                        if (request.name == "saved_opening_paces") {
                            evidenceCalls++
                            val rows =
                                Json.parseToJsonElement(request.messages.last().text).jsonObject
                            val result =
                                rows.entries.joinToString(",") { (key, value) ->
                                    val text = value.toString()
                                    val events =
                                        when {
                                            "Start at 25%" in text ->
                                                """[{"kind":"pace","quote":"Start at 25%"}]"""
                                            "Change to 35%" in text ->
                                                """[{"kind":"pace","quote":"Change to 35%"}]"""
                                            "Five points faster" in text ->
                                                """[{"kind":"adjustment","quote":"Five points faster"}]"""
                                            else -> "[]"
                                        }
                                    "\"" + key + "\":" + events
                                }
                            return TextResult.Completed("{" + result + "}")
                        }
                        assertTrue("read_user_history" in request.schema.toString())
                        if (choice == "new") {
                            return TextResult.Completed(
                                """{"proposal":{"action":"start","edits":[{"controls":{"speed_percent":42,"anchor_percent":null,"memory_cycles":null,"pace_variation_percent":null,"variation_mode":null}}],"reply":"Starting at 42%."}}"""
                            )
                        }
                        val props =
                            if (choice == "pace")
                                """"scope":"opening_paces","terms":[],"facts":[],"count":2,"following_adjustment":true"""
                            else
                                """"scope":"matching","terms":["juniper"],"facts":["checkpoint"],"count":0,"following_adjustment":false"""
                        val extra = if (choice == "mixed") ""","edits":{"speed":90}""" else ""
                        return TextResult.Completed(
                            """{"proposal":{"action":"read_user_history",$props$extra}}"""
                        )
                    }
                }
            val f =
                DebugFixture(this) { d ->
                    val cat = d.models.state.value
                    d.copy(
                        provider = { provider },
                        models =
                            InMemoryModels(
                                cat.copy(
                                    models =
                                        cat.models.mapValues { (_, m) ->
                                            m.copy(
                                                contextTokens = 65536,
                                                info =
                                                    m.info.copy(
                                                        provider = ProviderKind.ChatGpt,
                                                        capability = CapabilityLevel.Simple,
                                                    ),
                                            )
                                        }
                                )
                            ),
                    )
                }
            try {
                f.onboard()
                val chat = ChatId("archive")
                val other = ChatId("other")
                for (id in listOf(chat, other)) f.d.chats.create(
                    ChatSummary(id, "Test", "MagicHandy", Instant.DISTANT_PAST)
                )
                suspend fun add(id: ChatId, seq: Int, author: Author, text: String) {
                    f.d.chats.append(
                        id,
                        ChatEntry.Message(
                            EntryId(id.value + seq),
                            Instant.fromEpochMilliseconds(seq.toLong()),
                            author,
                            text,
                            null,
                        ),
                        PersonaId(""),
                        emptyList(),
                    ) {
                        true
                    }
                }
                val initial = listOf("Start at 25%", "Change to 35%", "Five points faster")
                initial.forEachIndexed { i, v -> add(chat, i, Author.You, v) }
                repeat(90) { i ->
                    add(
                        chat,
                        i + 3,
                        Author.You,
                        if (i == 18) "Checkpoint juniper" else "Message $i. Later baseline 30%.",
                    )
                }
                add(chat, 95, Author.Persona, "assistant-only juniper")
                add(other, 1, Author.You, "other-secret juniper")
                f.send(UserIntent.OpenChat(chat))
                fun ask(): ChatEntry.Message {
                    f.send(UserIntent.SendMessage("What did I ask earlier?"))
                    return f.core.state.value.chat.entries
                        .filterIsInstance<ChatEntry.Message>()
                        .last()
                }
                val result = ask()
                assertEquals(HistoryOutcome.Verified, result.history?.outcome)
                assertEquals("juniper", result.history?.sources?.single()?.text)
                assertEquals(null, result.receipt)
                choice = "forged"
                assertEquals(HistoryOutcome.Missing, ask().history?.outcome)
                choice = "pace"
                assertEquals(initial, ask().history?.sources?.map { it.text })
                val previous = calls
                choice = "mixed"
                assertEquals(HistoryOutcome.Failed, ask().history?.outcome)
                assertEquals(previous + 1, calls)
                assertEquals(3, evidenceCalls)
                choice = "unavailable"
                val failed = ask()
                assertEquals(HistoryOutcome.Failed, failed.history?.outcome)
                val users =
                    f.core.state.value.chat.entries.filterIsInstance<ChatEntry.Message>().count {
                        it.author == Author.You
                    }
                choice = "matching"
                f.send(UserIntent.RetryHistory(failed.id))
                val retried = f.core.state.value.chat.entries.filterIsInstance<ChatEntry.Message>()
                assertEquals(users, retried.count { it.author == Author.You })
                assertEquals(HistoryOutcome.Verified, retried.last().history?.outcome)
                assertEquals(RunPhase.Idle, f.core.state.value.run.phase)
                assertTrue(f.d.chats.state.value.memory.isEmpty())
                choice = "new"
                f.connect(DeviceId("handy"))
                val lookups = evidenceCalls
                f.send(UserIntent.SendMessage("Start at 42% now."))
                assertEquals(lookups, evidenceCalls)
                assertEquals(42, f.core.state.value.run.commandedPace?.value)
                f.core.emergencyStop(StopSource.AppFooter)
            } finally {
                f.scope.cancel()
            }
        }
}
