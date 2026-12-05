package com.tuhin118.morvax.data.repository

import android.content.ContentValues
import com.tuhin118.morvax.data.local.MorvaxDbHelper
import com.tuhin118.morvax.data.model.ChatMessage
import com.tuhin118.morvax.data.model.MessageRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ConversationRepository(private val dbHelper: MorvaxDbHelper) {

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    suspend fun ensureThreadAndLoad(threadId: Long): Long {
        val resolvedThreadId = dbHelper.runWriteTransaction { db ->
            val exists = db.rawQuery(
                "SELECT ${MorvaxDbHelper.COL_ID} FROM ${MorvaxDbHelper.TABLE_CONVERSATIONS} WHERE ${MorvaxDbHelper.COL_ID} = ?",
                arrayOf(threadId.toString())
            ).use { cursor ->
                cursor.moveToFirst()
            }

            if (exists) {
                threadId
            } else {
                val now = System.currentTimeMillis()
                val values = ContentValues().apply {
                    put(MorvaxDbHelper.COL_TITLE, "Primary Session")
                    put(MorvaxDbHelper.COL_CREATED_AT, now)
                    put(MorvaxDbHelper.COL_UPDATED_AT, now)
                }
                db.insertOrThrow(MorvaxDbHelper.TABLE_CONVERSATIONS, null, values)
            }
        }
        _messages.value = queryMessages(resolvedThreadId)
        return resolvedThreadId
    }

    suspend fun appendMessage(
        threadId: Long,
        role: MessageRole,
        content: String,
        activityTag: String,
        connectionTag: String
    ): ChatMessage {
        val now = System.currentTimeMillis()
        val insertedId = dbHelper.runWriteTransaction { db ->
            val values = ContentValues().apply {
                put(MorvaxDbHelper.COL_THREAD_ID, threadId)
                put(MorvaxDbHelper.COL_ROLE, role.name)
                put(MorvaxDbHelper.COL_CONTENT, content)
                put(MorvaxDbHelper.COL_ACTIVITY_TAG, activityTag)
                put(MorvaxDbHelper.COL_CONNECTION_TAG, connectionTag)
                put(MorvaxDbHelper.COL_CREATED_AT, now)
            }
            val msgId = db.insertOrThrow(MorvaxDbHelper.TABLE_MESSAGES, null, values)

            val threadUpdate = ContentValues().apply {
                put(MorvaxDbHelper.COL_UPDATED_AT, now)
            }
            db.update(
                MorvaxDbHelper.TABLE_CONVERSATIONS,
                threadUpdate,
                "${MorvaxDbHelper.COL_ID} = ?",
                arrayOf(threadId.toString())
            )
            msgId
        }

        _messages.value = queryMessages(threadId)
        return ChatMessage(
            id = insertedId,
            threadId = threadId,
            role = role,
            content = content,
            activityTag = activityTag,
            connectionTag = connectionTag,
            createdAt = now
        )
    }

    suspend fun deleteMessage(threadId: Long, messageId: Long) {
        dbHelper.runWriteTransaction { db ->
            db.delete(
                MorvaxDbHelper.TABLE_MESSAGES,
                "${MorvaxDbHelper.COL_ID} = ? AND ${MorvaxDbHelper.COL_THREAD_ID} = ?",
                arrayOf(messageId.toString(), threadId.toString())
            )
        }
        _messages.value = queryMessages(threadId)
    }

    suspend fun clearThread(threadId: Long): Long {
        val newThreadId = dbHelper.runWriteTransaction { db ->
            // Deleting conversation cascades to all linked messages via FOREIGN KEY ON DELETE CASCADE.
            db.delete(
                MorvaxDbHelper.TABLE_CONVERSATIONS,
                "${MorvaxDbHelper.COL_ID} = ?",
                arrayOf(threadId.toString())
            )
            val now = System.currentTimeMillis()
            val values = ContentValues().apply {
                put(MorvaxDbHelper.COL_TITLE, "Primary Session")
                put(MorvaxDbHelper.COL_CREATED_AT, now)
                put(MorvaxDbHelper.COL_UPDATED_AT, now)
            }
            db.insertOrThrow(MorvaxDbHelper.TABLE_CONVERSATIONS, null, values)
        }
        _messages.value = queryMessages(newThreadId)
        return newThreadId
    }

    private suspend fun queryMessages(threadId: Long): List<ChatMessage> {
        return dbHelper.runRead { db ->
            val list = mutableListOf<ChatMessage>()
            db.query(
                MorvaxDbHelper.TABLE_MESSAGES,
                null,
                "${MorvaxDbHelper.COL_THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                null,
                null,
                "${MorvaxDbHelper.COL_CREATED_AT} ASC, ${MorvaxDbHelper.COL_ID} ASC"
            ).use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_ID)
                val threadIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_THREAD_ID)
                val roleIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_ROLE)
                val contentIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_CONTENT)
                val actIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_ACTIVITY_TAG)
                val connIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_CONNECTION_TAG)
                val timeIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_CREATED_AT)

                while (cursor.moveToNext()) {
                    val role = runCatching {
                        MessageRole.valueOf(cursor.getString(roleIdx))
                    }.getOrDefault(MessageRole.SYSTEM_LOCAL)
                    list.add(
                        ChatMessage(
                            id = cursor.getLong(idIdx),
                            threadId = cursor.getLong(threadIdx),
                            role = role,
                            content = cursor.getString(contentIdx),
                            activityTag = cursor.getString(actIdx),
                            connectionTag = cursor.getString(connIdx),
                            createdAt = cursor.getLong(timeIdx)
                        )
                    )
                }
            }
            list
        }
    }
}
