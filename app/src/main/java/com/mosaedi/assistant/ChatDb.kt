package com.mosaedi.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** تخزين المحادثات محليًا (SQLite). استدعِ دوالها من خيط خلفي. */
class ChatDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "mosaedi.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE conversations (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "title TEXT NOT NULL, updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "conversation_id INTEGER NOT NULL, role TEXT NOT NULL, content TEXT NOT NULL, " +
                "is_local INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_messages_conv ON messages(conversation_id, id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // لا توجد ترقيات بعد (الإصدار 1).
    }

    fun createConversation(title: String): Long {
        val values = ContentValues().apply {
            put("title", title)
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insertOrThrow("conversations", null, values)
    }

    fun conversationExists(id: Long): Boolean {
        if (id <= 0) return false
        return readableDatabase.rawQuery("SELECT 1 FROM conversations WHERE id = ?", arrayOf(id.toString())).use {
            it.moveToFirst()
        }
    }

    fun addMessage(conversationId: Long, role: String, content: String, isLocal: Boolean = false): ChatMessage {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("conversation_id", conversationId)
            put("role", role)
            put("content", content)
            put("is_local", if (isLocal) 1 else 0)
            put("created_at", now)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow("messages", null, values)
            val touch = ContentValues().apply { put("updated_at", now) }
            db.update("conversations", touch, "id = ?", arrayOf(conversationId.toString()))
            db.setTransactionSuccessful()
            return ChatMessage(id, conversationId, role, content, isLocal, now)
        } finally {
            db.endTransaction()
        }
    }

    fun messages(conversationId: Long): List<ChatMessage> {
        val out = ArrayList<ChatMessage>()
        readableDatabase.query(
            "messages",
            arrayOf("id", "conversation_id", "role", "content", "is_local", "created_at"),
            "conversation_id = ?", arrayOf(conversationId.toString()), null, null, "id ASC"
        ).use { c ->
            while (c.moveToNext()) {
                out.add(ChatMessage(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getInt(4) == 1, c.getLong(5)))
            }
        }
        return out
    }

    fun conversations(): List<Conversation> {
        val out = ArrayList<Conversation>()
        readableDatabase.query(
            "conversations", arrayOf("id", "title", "updated_at"),
            null, null, null, null, "updated_at DESC"
        ).use { c ->
            while (c.moveToNext()) out.add(Conversation(c.getLong(0), c.getString(1), c.getLong(2)))
        }
        return out
    }

    fun deleteConversation(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "conversation_id = ?", arrayOf(id.toString()))
            db.delete("conversations", "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", null, null)
            db.delete("conversations", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
