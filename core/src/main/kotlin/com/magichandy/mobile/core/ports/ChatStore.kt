package com.magichandy.mobile.core.ports

import com.magichandy.mobile.core.api.Author
import com.magichandy.mobile.core.api.ChatEntry
import com.magichandy.mobile.core.api.ChatId
import com.magichandy.mobile.core.api.ChatSummary
import com.magichandy.mobile.core.api.EntryId
import com.magichandy.mobile.core.api.PersonaId
import kotlinx.coroutines.flow.StateFlow

/** Largest model window (512 prior dialogue entries) plus the current message. */
public const val recentChatEntryLimit: Int = 513

/** Bounded input shared by the model request and its stored-message count, newest first. */
public fun List<ChatEntry>.recentModelEntries(): Sequence<ChatEntry> =
    asReversed().asSequence().take(recentChatEntryLimit)

/** A saved chat and its ordered transcript. */
public data class SavedChat(
    public val summary: ChatSummary,
    public val messages: List<ChatEntry>,
    public val hasOlderMessages: Boolean = false,
)

/** Keep the chat list's speaker current while preserving attribution on individual messages. */
public fun ChatSummary.after(entry: ChatEntry): ChatSummary =
    copy(
        title =
            if (title.isBlank() && entry is ChatEntry.Message && entry.author == Author.You)
                entry.text.trim().take(48)
            else title,
        lastActivity = entry.at,
        personaName = (entry as? ChatEntry.Message)?.speaker ?: personaName,
    )

/** Immutable transaction view of conversations and persona-scoped memory. */
public data class ChatArchive(
    public val chats: Map<ChatId, SavedChat> = emptyMap(),
    public val memory: Map<PersonaId, List<String>> = emptyMap(),
)

/** Alpha.89 admits at most 200 distinct durable facts. A duplicate consumes no additional slot. */
public fun newMemories(existing: List<String>, proposed: List<String>): List<String> {
    if (proposed.isEmpty() || existing.size >= 200) return emptyList()
    val known = existing.toMutableSet()
    return proposed
        .asSequence()
        .filter { it.isNotBlank() && known.add(it) }
        .take(200 - existing.size)
        .toList()
}

/** One transaction commits a validated assistant turn together with its memory changes. */
public interface ChatStore {
    /** At most seven short original user remarks in the interval between button observations. */
    public suspend fun holdRemarks(
        chat: ChatId,
        after: EntryId?,
        through: EntryId,
    ): List<ChatEntry.Message> {
        val rows = state.value.chats[chat]?.messages ?: return emptyList()
        val last = rows.indexOfFirst { it.id == through }
        val start =
            if (after == null) 0
            else
                rows.indexOfFirst { it.id == after }.takeIf { it >= 0 }?.plus(1)
                    ?: return emptyList()
        if (last < start) return emptyList()
        return rows
            .subList(start, last + 1)
            .asReversed()
            .asSequence()
            .filterIsInstance<ChatEntry.Message>()
            .filter { it.author == Author.You && it.text.toByteArray(Charsets.UTF_8).size <= 384 }
            .take(7)
            .toList()
            .asReversed()
    }

    public suspend fun holdFeedback(chat: ChatId): HoldFeedback = HoldFeedback()

    /**
     * Store only confirmed mechanical observations, while this chat and revision still own them.
     */
    public suspend fun updateHoldFeedback(
        chat: ChatId,
        admitted: () -> Boolean,
        edit: (HoldFeedback) -> HoldFeedback,
    ) {}

    /**
     * Original user rows strictly before the admitted message. Terms are literal and scoped to one
     * chat.
     */
    public suspend fun historyBefore(
        chat: ChatId,
        before: EntryId,
        terms: List<String>,
    ): List<ChatEntry.Message> {
        val saved = state.value.chats[chat] ?: return emptyList()
        val end = saved.messages.indexOfFirst { it.id == before }
        if (end < 0 || terms.isEmpty() && saved.hasOlderMessages) return emptyList()
        val rows =
            saved.messages.subList(0, end).filterIsInstance<ChatEntry.Message>().filter {
                it.author == Author.You
            }
        return boundHistory(
            if (terms.isEmpty()) rows
            else
                rows.asReversed().filter { row ->
                    terms.any { row.text.contains(it, ignoreCase = true) }
                }
        )
    }

    /** Load the named chat's bounded transcript when its screen opens. */
    public suspend fun loadPage(chat: ChatId) {}

    /** Read at most [limit] entries from the beginning of this conversation, in storage order. */
    public suspend fun opening(chat: ChatId, limit: Int): List<ChatEntry> =
        state.value.chats[chat]?.messages.orEmpty().take(limit)

    /** Prepend older entries before [oldest] if the same chat and cursor are still open. */
    public suspend fun loadOlder(chat: ChatId, oldest: EntryId) {}

    /**
     * Release older cached messages under memory pressure. Durable messages and run state survive.
     */
    public suspend fun trimPages() {}

    /**
     * Latest committed snapshot. The Room adapter can present a bounded page of each transcript.
     */
    public val state: StateFlow<ChatArchive>

    /** Create the chat if missing. Never overwrite a transcript that is already present. */
    public suspend fun create(chat: ChatSummary)

    /**
     * Append the entry exactly once. Recheck [admitted] inside the transaction immediately before
     * commit.
     */
    public suspend fun append(
        chat: ChatId,
        entry: ChatEntry,
        persona: PersonaId,
        memories: List<String>,
        admitted: () -> Boolean,
    ): Boolean

    /** Remove only the selected persona's memory. */
    public suspend fun clearMemory(persona: PersonaId)

    /** Delete all conversations and their memory in one transaction. */
    public suspend fun clearAll()
}

/** Admit whole original user messages only. The current question has its own provider budget. */
public fun boundHistory(rows: List<ChatEntry.Message>): List<ChatEntry.Message> {
    var bytes = 0
    return rows.take(16).takeWhile {
        bytes += it.text.toByteArray(Charsets.UTF_8).size
        bytes <= 4096
    }
}
