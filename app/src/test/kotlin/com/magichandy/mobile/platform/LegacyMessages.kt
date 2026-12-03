package com.magichandy.mobile.platform

import android.database.sqlite.SQLiteDatabase

/** Recreate the released message layout before opening an older test database with Room. */
internal fun SQLiteDatabase.restoreLegacyMessages(pagingIndex: Boolean) {
    execSQL(
        "CREATE TABLE legacy_messages (sequence INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,entryId TEXT NOT NULL,chatId TEXT NOT NULL,payload TEXT NOT NULL)"
    )
    execSQL("INSERT INTO legacy_messages SELECT sequence,entryId,chatId,payload FROM messages")
    execSQL("DROP TABLE messages")
    execSQL("ALTER TABLE legacy_messages RENAME TO messages")
    execSQL("CREATE UNIQUE INDEX index_messages_entryId ON messages(entryId)")
    if (pagingIndex)
        execSQL("CREATE INDEX index_messages_chatId_sequence ON messages(chatId,sequence)")
}
