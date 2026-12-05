package com.tuhin118.morvax.data.repository

import android.content.ContentValues
import com.tuhin118.morvax.data.local.MorvaxDbHelper
import com.tuhin118.morvax.data.model.MemoryCategory
import com.tuhin118.morvax.data.model.MemoryEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MemoryRepository(private val dbHelper: MorvaxDbHelper) {

    private val _memoryItems = MutableStateFlow<List<MemoryEntry>>(emptyList())
    val memoryItems: StateFlow<List<MemoryEntry>> = _memoryItems.asStateFlow()

    suspend fun loadAllConsented() {
        _memoryItems.value = queryConsentedMemories()
    }

    suspend fun createMemory(
        category: MemoryCategory,
        title: String,
        content: String,
        userConsented: Boolean
    ): Long {
        require(userConsented) {
            "Explicit user consent is required before saving a memory entry."
        }
        val trimmedTitle = title.trim()
        val trimmedContent = content.trim()
        require(trimmedTitle.isNotEmpty() && trimmedContent.isNotEmpty()) {
            "Memory title and content must not be blank."
        }

        val now = System.currentTimeMillis()
        val insertedId = dbHelper.runWriteTransaction { db ->
            val values = ContentValues().apply {
                put(MorvaxDbHelper.COL_CATEGORY, category.storageKey)
                put(MorvaxDbHelper.COL_TITLE, trimmedTitle)
                put(MorvaxDbHelper.COL_CONTENT, trimmedContent)
                put(MorvaxDbHelper.COL_USER_CONSENTED, 1)
                put(MorvaxDbHelper.COL_CREATED_AT, now)
                put(MorvaxDbHelper.COL_UPDATED_AT, now)
            }
            db.insertOrThrow(MorvaxDbHelper.TABLE_MEMORY_ITEMS, null, values)
        }
        _memoryItems.value = queryConsentedMemories()
        return insertedId
    }

    suspend fun updateMemory(
        id: Long,
        category: MemoryCategory,
        title: String,
        content: String,
        userConsented: Boolean
    ) {
        require(userConsented) {
            "Explicit user consent is required before modifying a memory entry."
        }
        val trimmedTitle = title.trim()
        val trimmedContent = content.trim()
        require(trimmedTitle.isNotEmpty() && trimmedContent.isNotEmpty()) {
            "Memory title and content must not be blank."
        }

        val now = System.currentTimeMillis()
        dbHelper.runWriteTransaction { db ->
            val values = ContentValues().apply {
                put(MorvaxDbHelper.COL_CATEGORY, category.storageKey)
                put(MorvaxDbHelper.COL_TITLE, trimmedTitle)
                put(MorvaxDbHelper.COL_CONTENT, trimmedContent)
                put(MorvaxDbHelper.COL_USER_CONSENTED, 1)
                put(MorvaxDbHelper.COL_UPDATED_AT, now)
            }
            db.update(
                MorvaxDbHelper.TABLE_MEMORY_ITEMS,
                values,
                "${MorvaxDbHelper.COL_ID} = ?",
                arrayOf(id.toString())
            )
        }
        _memoryItems.value = queryConsentedMemories()
    }

    suspend fun deleteMemory(id: Long) {
        dbHelper.runWriteTransaction { db ->
            db.delete(
                MorvaxDbHelper.TABLE_MEMORY_ITEMS,
                "${MorvaxDbHelper.COL_ID} = ?",
                arrayOf(id.toString())
            )
        }
        _memoryItems.value = queryConsentedMemories()
    }

    suspend fun clearAllMemory() {
        dbHelper.runWriteTransaction { db ->
            db.delete(MorvaxDbHelper.TABLE_MEMORY_ITEMS, null, null)
        }
        _memoryItems.value = emptyList()
    }

    private suspend fun queryConsentedMemories(): List<MemoryEntry> {
        return dbHelper.runRead { db ->
            val list = mutableListOf<MemoryEntry>()
            db.query(
                MorvaxDbHelper.TABLE_MEMORY_ITEMS,
                null,
                "${MorvaxDbHelper.COL_USER_CONSENTED} = 1",
                null,
                null,
                null,
                "${MorvaxDbHelper.COL_UPDATED_AT} DESC, ${MorvaxDbHelper.COL_ID} DESC"
            ).use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_ID)
                val catIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_CATEGORY)
                val titleIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_TITLE)
                val contentIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_CONTENT)
                val consentIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_USER_CONSENTED)
                val createdIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_CREATED_AT)
                val updatedIdx = cursor.getColumnIndexOrThrow(MorvaxDbHelper.COL_UPDATED_AT)

                while (cursor.moveToNext()) {
                    list.add(
                        MemoryEntry(
                            id = cursor.getLong(idIdx),
                            category = MemoryCategory.fromKey(cursor.getString(catIdx)),
                            title = cursor.getString(titleIdx),
                            content = cursor.getString(contentIdx),
                            userConsented = cursor.getInt(consentIdx) == 1,
                            createdAt = cursor.getLong(createdIdx),
                            updatedAt = cursor.getLong(updatedIdx)
                        )
                    )
                }
            }
            list
        }
    }
}
