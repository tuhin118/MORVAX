package com.tuhin118.morvax.data.repository

import android.content.ContentValues
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiMessage
import com.tuhin118.morvax.ai.model.AiRole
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
        if (role == MessageRole.ASSISTANT_AI) {
            require(content.isNotBlank()) {
                "Assistant AI message content must not be empty."
            }
        } else {
            require(content.isNotEmpty()) {
                "Message content must not be empty."
            }
        }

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

    suspend fun appendAiAssistantMessage(
        threadId: Long,
        content: String,
        activityTag: String,
        connectionTag: String
    ): ChatMessage {
        val trimmed = content.trim()
        require(trimmed.isNotEmpty()) {
            "Cannot persist an empty or invalid assistant AI reply."
        }
        return appendMessage(
            threadId = threadId,
            role = MessageRole.ASSISTANT_AI,
            content = trimmed,
            activityTag = activityTag,
            connectionTag = connectionTag
        )
    }

    /**
     * Builds prior AI context messages (`USER` and `ASSISTANT_AI` only; excludes `SYSTEM_LOCAL`)
     * to pass into `IntentUnderstandingEngine.analyze(pendingUserInput, history)`.
     *
     * Reserves room in the 12-message / 12,000-character budget so the latest USER input
     * is always included in full without silent truncation of any message.
     */
    suspend fun getAiContextHistoryForPendingInput(
        threadId: Long,
        pendingUserInput: String
    ): List<AiMessage> {
        val trimmedPending = pendingUserInput.trim()
        if (trimmedPending.isEmpty() || trimmedPending.length > AiBounds.MAX_CONTEXT_TOTAL_CHARS) {
            return emptyList()
        }

        val maxPriorMessages = (AiBounds.MAX_CONTEXT_MESSAGES - 1).coerceAtLeast(0)
        val remainingCharBudget = AiBounds.MAX_CONTEXT_TOTAL_CHARS - trimmedPending.length
        if (maxPriorMessages == 0 || remainingCharBudget <= 0) {
            return emptyList()
        }

        val recentDesc = queryRecentConversationalMessagesDesc(
            threadId = threadId,
            limit = maxPriorMessages
        )
        return selectCompleteContextChronological(
            messagesDesc = recentDesc,
            maxMessages = maxPriorMessages,
            maxChars = remainingCharBudget
        )
    }

    /**
     * Builds AI context from persisted messages in [threadId] when the latest USER message
     * is already stored in SQLite. Excludes `SYSTEM_LOCAL` rows, guarantees the latest USER
     * message is included intact, and enforces max 12 messages / 12,000 characters without
     * silently truncating any message.
     */
    suspend fun getPersistedAiContext(threadId: Long): List<AiMessage> {
        val recentDesc = queryRecentConversationalMessagesDesc(
            threadId = threadId,
            limit = AiBounds.MAX_CONTEXT_MESSAGES
        )
        if (recentDesc.isEmpty()) return emptyList()

        val latestUserIdx = recentDesc.indexOfFirst { it.role == MessageRole.USER }
        if (latestUserIdx == -1) return emptyList()

        val latestUserMessage = recentDesc[latestUserIdx]
        if (latestUserMessage.content.isBlank() ||
            latestUserMessage.content.length > AiBounds.MAX_CONTEXT_TOTAL_CHARS
        ) {
            return emptyList()
        }

        val olderCandidatesDesc = recentDesc.drop(latestUserIdx + 1)
        val maxPriorMessages = (AiBounds.MAX_CONTEXT_MESSAGES - 1).coerceAtLeast(0)
        val remainingCharBudget = AiBounds.MAX_CONTEXT_TOTAL_CHARS - latestUserMessage.content.length

        val priorChronological = selectCompleteContextChronological(
            messagesDesc = olderCandidatesDesc,
            maxMessages = maxPriorMessages,
            maxChars = remainingCharBudget
        )

        return buildList(priorChronological.size + 1) {
            addAll(priorChronological)
            add(AiMessage(role = AiRole.USER, content = latestUserMessage.content))
        }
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

    private fun selectCompleteContextChronological(
        messagesDesc: List<ChatMessage>,
        maxMessages: Int,
        maxChars: Int
    ): List<AiMessage> {
        if (messagesDesc.isEmpty() || maxMessages <= 0 || maxChars <= 0) {
            return emptyList()
        }
        val selectedReversed = mutableListOf<AiMessage>()
        var remainingChars = maxChars

        for (msg in messagesDesc) {
            if (selectedReversed.size >= maxMessages) break
            val aiRole = when (msg.role) {
                MessageRole.USER -> AiRole.USER
                MessageRole.ASSISTANT_AI -> AiRole.MODEL
                MessageRole.SYSTEM_LOCAL -> continue
            }
            if (msg.content.isBlank()) continue
            if (msg.content.length > remainingChars) {
                // Stop collecting older messages rather than silently truncating message content.
                break
            }
            selectedReversed.add(AiMessage(role = aiRole, content = msg.content))
            remainingChars -= msg.content.length
            if (remainingChars <= 0) break
        }
        return selectedReversed.reversed()
    }

    private suspend fun queryRecentConversationalMessagesDesc(
        threadId: Long,
        limit: Int
    ): List<ChatMessage> {
        return dbHelper.runRead { db ->
            val list = mutableListOf<ChatMessage>()
            db.query(
                MorvaxDbHelper.TABLE_MESSAGES,
                null,
                "${MorvaxDbHelper.COL_THREAD_ID} = ? AND ${MorvaxDbHelper.COL_ROLE} IN (?, ?)",
                arrayOf(
                    threadId.toString(),
                    MessageRole.USER.name,
                    MessageRole.ASSISTANT_AI.name
                ),
                null,
                null,
                "${MorvaxDbHelper.COL_CREATED_AT} DESC, ${MorvaxDbHelper.COL_ID} DESC",
                limit.toString()
            ).use { cursor ->
                readMessagesFromCursor(cursor, list)
            }
            list
        }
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
                readMessagesFromCursor(cursor, list)
            }
            list
        }
    }

    private fun readMessagesFromCursor(
        cursor: android.database.Cursor,
        target: MutableList<ChatMessage>
    ) {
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
            target.add(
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
}