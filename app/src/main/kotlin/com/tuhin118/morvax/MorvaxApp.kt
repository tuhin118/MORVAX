package com.tuhin118.morvax

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.tuhin118.morvax.di.AppContainer
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MorvaxApp : Application() {

    lateinit var appContainer: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var startedActivityCount = 0
    private var isProcessInForeground = false
    private var lastLoggedTrimLevel: Int? = null

    private val _isConfirmedForeground = MutableStateFlow(false)
    val isConfirmedForeground: StateFlow<Boolean> = _isConfirmedForeground.asStateFlow()

    private val pendingBackgroundRunnable: Runnable = object : Runnable {
        override fun run() {
            if (startedActivityCount == 0 && isProcessInForeground) {
                isProcessInForeground = false
                _isConfirmedForeground.value = false
                appContainer.systemLogManager.log(
                    eventCode = SystemLogEventCode.APP_ENTERED_BACKGROUND,
                    source = SystemLogSource.MORVAX_APP
                )
                appScope.launch {
                    appContainer.capabilityPermissionEvaluator.onBackgroundOrLifecycleUncertain()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        appContainer = AppContainer(
            context = applicationContext,
            isConfirmedForegroundProvider = { _isConfirmedForeground.value }
        )
        appContainer.systemLogManager.log(
            eventCode = SystemLogEventCode.APP_INITIALIZED,
            source = SystemLogSource.MORVAX_APP
        )
        registerActivityLifecycleCallbacks(lifecycleCallbacks)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::appContainer.isInitialized) return
        val isSignificantPressure =
            level == TRIM_MEMORY_RUNNING_LOW ||
                level == TRIM_MEMORY_RUNNING_CRITICAL ||
                level == TRIM_MEMORY_COMPLETE
        if (!isSignificantPressure) return
        if (lastLoggedTrimLevel == level) return

        lastLoggedTrimLevel = level
        appContainer.systemLogManager.log(
            eventCode = SystemLogEventCode.MEMORY_TRIM_SIGNAL,
            source = SystemLogSource.MORVAX_APP,
            metadata = mapOf(LogMetadataKey.TRIM_LEVEL to LogScalar.IntVal(level))
        )
    }

    private val lifecycleCallbacks = object : ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) {
            mainHandler.removeCallbacks(pendingBackgroundRunnable)
            startedActivityCount += 1
            _isConfirmedForeground.value = true
            if (startedActivityCount == 1 && !isProcessInForeground) {
                isProcessInForeground = true
                lastLoggedTrimLevel = null
                appContainer.systemLogManager.log(
                    eventCode = SystemLogEventCode.APP_ENTERED_FOREGROUND,
                    source = SystemLogSource.MORVAX_APP
                )
            }
        }

        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) {
            startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
            if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
                // Immediately fail-closed foreground state for SESSION approvals.
                _isConfirmedForeground.value = false
                if (isProcessInForeground) {
                    mainHandler.removeCallbacks(pendingBackgroundRunnable)
                    mainHandler.postDelayed(pendingBackgroundRunnable, BACKGROUND_DEBOUNCE_MS)
                }
            }
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    companion object {
        private const val BACKGROUND_DEBOUNCE_MS = 700L
    }
}
