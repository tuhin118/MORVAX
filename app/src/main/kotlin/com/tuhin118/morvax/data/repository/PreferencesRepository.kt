package com.tuhin118.morvax.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting
import com.tuhin118.morvax.data.model.UserPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

class PreferencesRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val writeMutex = Mutex()
    private val _preferences = MutableStateFlow(readFromDisk())
    val preferences: StateFlow<UserPreferences> = _preferences.asStateFlow()

    suspend fun setPerformanceProfile(profile: PerformanceProfile) {
        updatePrefs {
            putString(KEY_PERFORMANCE_PROFILE, profile.name)
        }
    }

    suspend fun setReducedMotion(setting: ReducedMotionSetting) {
        updatePrefs {
            putString(KEY_REDUCED_MOTION, setting.name)
        }
    }

    suspend fun setActiveThreadId(threadId: Long) {
        updatePrefs {
            putLong(KEY_ACTIVE_THREAD_ID, threadId)
        }
    }

    private suspend fun updatePrefs(editBlock: SharedPreferences.Editor.() -> Unit) {
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val editor = prefs.edit()
                editor.editBlock()
                val committed = editor.commit()
                if (!committed) {
                    throw IOException("Failed to write preferences to SharedPreferences.")
                }
                _preferences.value = readFromDisk()
            }
        }
    }

    private fun readFromDisk(): UserPreferences {
        val profileName = prefs.getString(KEY_PERFORMANCE_PROFILE, PerformanceProfile.LOW.name)
        val profile = runCatching {
            PerformanceProfile.valueOf(profileName ?: PerformanceProfile.LOW.name)
        }.getOrDefault(PerformanceProfile.LOW)

        val motionName = prefs.getString(KEY_REDUCED_MOTION, ReducedMotionSetting.AUTO.name)
        val motionSetting = runCatching {
            ReducedMotionSetting.valueOf(motionName ?: ReducedMotionSetting.AUTO.name)
        }.getOrDefault(ReducedMotionSetting.AUTO)

        val activeThreadId = prefs.getLong(KEY_ACTIVE_THREAD_ID, 1L).coerceAtLeast(1L)

        return UserPreferences(
            performanceProfile = profile,
            reducedMotionSetting = motionSetting,
            activeThreadId = activeThreadId
        )
    }

    companion object {
        private const val PREFS_NAME = "morvax_prefs"
        private const val KEY_PERFORMANCE_PROFILE = "performance_profile"
        private const val KEY_REDUCED_MOTION = "reduced_motion_setting"
        private const val KEY_ACTIVE_THREAD_ID = "active_thread_id"
    }
}
