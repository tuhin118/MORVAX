package com.tuhin118.morvax.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import com.tuhin118.morvax.core.system.DeviceDiagnostics
import com.tuhin118.morvax.data.local.MorvaxDbHelper
import com.tuhin118.morvax.data.repository.ConversationRepository
import com.tuhin118.morvax.data.repository.MemoryRepository
import com.tuhin118.morvax.data.repository.PreferencesRepository
import com.tuhin118.morvax.ui.workspace.MorvaxWorkspaceViewModel

class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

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
        ConnectivityMonitor(appContext)
    }

    val deviceDiagnostics: DeviceDiagnostics by lazy {
        DeviceDiagnostics(appContext)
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
                        deviceDiagnostics = deviceDiagnostics
                    ) as T
                }
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
        }
}
