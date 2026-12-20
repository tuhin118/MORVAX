package com.tuhin118.morvax.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.tuhin118.morvax.ai.fallback.ThreeKeyFallbackEngine
import com.tuhin118.morvax.ai.manager.AiProviderConfigRepository
import com.tuhin118.morvax.ai.manager.AiProviderManager
import com.tuhin118.morvax.ai.network.AiHttpClient
import com.tuhin118.morvax.ai.providers.GeminiProviderAdapter
import com.tuhin118.morvax.ai.registry.DynamicProviderRegistry
import com.tuhin118.morvax.core.security.ApiKeyVault
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import com.tuhin118.morvax.core.system.DeviceDiagnostics
import com.tuhin118.morvax.data.local.MorvaxDbHelper
import com.tuhin118.morvax.data.repository.ConversationRepository
import com.tuhin118.morvax.data.repository.MemoryRepository
import com.tuhin118.morvax.data.repository.PreferencesRepository
import com.tuhin118.morvax.intent.engine.IntentUnderstandingEngine
import com.tuhin118.morvax.intent.validator.IntentResponseValidator
import com.tuhin118.morvax.logs.local.MorvaxSystemDbHelper
import com.tuhin118.morvax.logs.manager.SystemLogManager
import com.tuhin118.morvax.logs.repository.SystemLogRepository
import com.tuhin118.morvax.logs.sanitizer.SystemLogSanitizer
import com.tuhin118.morvax.ui.workspace.MorvaxWorkspaceViewModel

class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    // Phase A System Logs Foundation (Separate DB from morvax_local.db)
    val systemDbHelper: MorvaxSystemDbHelper by lazy {
        MorvaxSystemDbHelper(appContext)
    }

    val systemLogSanitizer: SystemLogSanitizer by lazy {
        SystemLogSanitizer()
    }

    val systemLogRepository: SystemLogRepository by lazy {
        SystemLogRepository(systemDbHelper)
    }

    val systemLogManager: SystemLogManager by lazy {
        SystemLogManager(
            sanitizer = systemLogSanitizer,
            repository = systemLogRepository
        )
    }

    // Phase 1 Core Data & System Singletons
    val dbHelper: MorvaxDbHelper by lazy {
        MorvaxDbHelper(appContext)
    }

    val preferencesRepository: PreferencesRepository by lazy {
        PreferencesRepository(appContext)
    }

    val conversationRepository: ConversationRepository by lazy {
        ConversationRepository(dbHelper)
    }

    val memoryRepository: MemoryRepository by lazy {
        MemoryRepository(dbHelper)
    }

    val connectivityMonitor: ConnectivityMonitor by lazy {
        ConnectivityMonitor(appContext, systemLogManager)
    }

    val deviceDiagnostics: DeviceDiagnostics by lazy {
        DeviceDiagnostics(appContext)
    }

    // Phase 2 & Phase B Security, Provider Registry, Fallback & Intent Singletons
    val apiKeyVault: ApiKeyVault by lazy {
        ApiKeyVault(appContext)
    }

    val aiHttpClient: AiHttpClient by lazy {
        AiHttpClient()
    }

    val geminiProviderAdapter: GeminiProviderAdapter by lazy {
        GeminiProviderAdapter(aiHttpClient)
    }

    val dynamicProviderRegistry: DynamicProviderRegistry by lazy {
        DynamicProviderRegistry(
            initialAdapters = listOf(geminiProviderAdapter)
        )
    }

    val aiProviderConfigRepository: AiProviderConfigRepository by lazy {
        AiProviderConfigRepository(
            context = appContext,
            providerRegistry = dynamicProviderRegistry
        )
    }

    val threeKeyFallbackEngine: ThreeKeyFallbackEngine by lazy {
        ThreeKeyFallbackEngine(
            providerRegistry = dynamicProviderRegistry,
            apiKeyVault = apiKeyVault,
            connectivityMonitor = connectivityMonitor,
            systemLogManager = systemLogManager
        )
    }

    val aiProviderManager: AiProviderManager by lazy {
        AiProviderManager(
            configRepository = aiProviderConfigRepository,
            providerRegistry = dynamicProviderRegistry,
            fallbackEngine = threeKeyFallbackEngine,
            apiKeyVault = apiKeyVault,
            systemLogManager = systemLogManager
        )
    }

    val intentResponseValidator: IntentResponseValidator by lazy {
        IntentResponseValidator()
    }

    val intentUnderstandingEngine: IntentUnderstandingEngine by lazy {
        IntentUnderstandingEngine(
            aiProviderManager = aiProviderManager,
            responseValidator = intentResponseValidator
        )
    }

    val workspaceViewModelFactory: ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                if (modelClass.isAssignableFrom(MorvaxWorkspaceViewModel::class.java)) {
                    return MorvaxWorkspaceViewModel(
                        preferencesRepository = preferencesRepository,
                        conversationRepository = conversationRepository,
                        memoryRepository = memoryRepository,
                        connectivityMonitor = connectivityMonitor,
                        deviceDiagnostics = deviceDiagnostics,
                        apiKeyVault = apiKeyVault,
                        aiProviderConfigRepository = aiProviderConfigRepository,
                        aiProviderManager = aiProviderManager,
                        intentUnderstandingEngine = intentUnderstandingEngine,
                        systemLogManager = systemLogManager
                    ) as T
                }
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
        }
}