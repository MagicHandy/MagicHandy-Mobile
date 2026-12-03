// Adapted from internal/chat/history_lookup.go at d8b484be.
package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.Author
import com.magichandy.mobile.core.api.ChatEntry
import com.magichandy.mobile.core.api.ChatId
import com.magichandy.mobile.core.api.ConnectionId
import com.magichandy.mobile.core.api.EntryId
import com.magichandy.mobile.core.api.HistoryEvidence
import com.magichandy.mobile.core.api.HistoryOutcome
import com.magichandy.mobile.core.api.HistoryQuote
import com.magichandy.mobile.core.chat.HistoryQuery
import com.magichandy.mobile.core.chat.historyEvidence
import com.magichandy.mobile.core.ports.StructuredProvider
import java.io.IOException
import java.util.UUID

/**
 * Both the initial read and an explicit retry end here. This path has no dependency on playback.
 */
internal suspend fun CoreDependencies.savedHistoryAnswer(
    chat: ChatId,
    before: EntryId,
    question: String,
    provider: StructuredProvider,
    connection: ConnectionId,
    query: HistoryQuery?,
    current: () -> Boolean,
): ChatEntry.Message? {
    if (!current()) return null
    val evidence =
        if (query == null) HistoryEvidence(HistoryOutcome.Failed)
        else
            try {
                val rows = chats.historyBefore(chat, before, query.terms)
                historyEvidence(query, question, rows, provider, current)
            } catch (_: IOException) {
                HistoryEvidence(HistoryOutcome.Failed)
            }
    if (!current()) return null
    return ChatEntry.Message(
        EntryId(UUID.randomUUID().toString()),
        clock.now(),
        Author.Persona,
        evidence.sources.joinToString(" · ") { "“" + it.text + "”" },
        null,
        history =
            evidence.copy(
                connection = connection.takeIf { query != null },
                sources = deduplicateOriginals(evidence),
            ),
    )
}

private fun deduplicateOriginals(evidence: HistoryEvidence): List<HistoryQuote> {
    val seen = mutableSetOf<EntryId>()
    return evidence.sources.map { if (seen.add(it.entry)) it else it.copy(original = it.text) }
}
