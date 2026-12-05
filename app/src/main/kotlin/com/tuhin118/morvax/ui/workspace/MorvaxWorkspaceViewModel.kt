package com.tuhin118.morvax.ui.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.core.state.MorvaxActivityState
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import com.tuhin118.morvax.core.system.DeviceDiagnostics
import com.tuhin118.morvax.data.model.MemoryCategory
import com.tuhin118.morvax.data.model.MessageRole
import com.tuhin118.morvax.data.repository.ConversationRepository
import com.tuhin118.morvax.data.repository.MemoryRepository
import com.tuhin118.morvax.data.repository.PreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MorvaxWorkspaceViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val conversationRepository: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val connectivityMonitor: ConnectivityMonitor,
    private val deviceDiagnostics: DeviceDiagnostics
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        MorvaxWorkspaceUiState(
            connectionMode = connectivityMonitor.connectionMode.value,
            preferences = preferencesRepository.preferences.value,
            diagnostics = deviceDiagnostics.capture()
        )
    )
    val uiState: StateFlow<MorvaxWorkspaceUiState> = _uiState.asStateFlow()

    private var activeOperationJob: Job? = null
    private var activeOperationToken: Long = 0L

    init {
        observeSources()
        bootstrapLocalStores()
    }

    private fun observeSources() {
        viewModelScope.launch {
            connectivityMonitor.connectionMode.collectLatest { mode ->
                _uiState.update { it.copy(connectionMode = mode) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.preferences.collectLatest { prefs ->
                _uiState.update { it.copy(preferences = prefs) }
            }
        }
        viewModelScope.launch {
            conversationRepository.messages.collectLatest { list ->
                _uiState.update { it.copy(messages = list) }
            }
        }
        viewModelScope.launch {
            memoryRepository.memoryItems.collectLatest { items ->
                _uiState.update { it.copy(memoryItems = items) }
            }
        }
    }

    private fun bootstrapLocalStores() {
        val token = nextOperationToken()
        activeOperationJob = viewModelScope.launch {
            try {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.EXECUTING,
                        isOperationActive = true,
                        statusDetail = "Loading local foundation..."
                    )
                }
                val savedThreadId = preferencesRepository.preferences.value.activeThreadId
                val resolvedId = conversationRepository.ensureThreadAndLoad(savedThreadId)
                if (resolvedId != savedThreadId) {
                    preferencesRepository.setActiveThreadId(resolvedId)
                }
                memoryRepository.loadAllConsented()
                if (isCurrentToken(token) && isActive) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.IDLE,
                            isOperationActive = false,
                            statusDetail = "Local Foundation Ready",
                            diagnostics = deviceDiagnostics.capture()
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Database error: ${t.message ?: "Unknown"}",
                            transientNotice = "Local database failed to initialize."
                        )
                    }
                }
            } finally {
                if (isCurrentToken(token) && _uiState.value.isOperationActive) {
                    _uiState.update { it.copy(isOperationActive = false) }
                }
            }
        }
    }

    fun onEvent(event: MorvaxControlEvent) {
        when (event) {
            is MorvaxControlEvent.UpdateDraftInput -> {
                _uiState.update { it.copy(draftInput = event.text) }
            }
            MorvaxControlEvent.SubmitInput -> handleSubmitInput()
            MorvaxControlEvent.CancelActiveOperation -> cancelAndReset("Operation cancelled")
            MorvaxControlEvent.StopSession -> cancelAndReset("Session stopped")
            is MorvaxControlEvent.DeleteMessage -> handleDeleteMessage(event.messageId)
            MorvaxControlEvent.ClearActiveThread -> handleClearActiveThread()
            is MorvaxControlEvent.SelectPerformanceProfile -> updatePerformanceProfile(event.profile)
            is MorvaxControlEvent.SelectReducedMotion -> updateReducedMotion(event.setting)
            is MorvaxControlEvent.CreateMemoryWithConsent -> handleCreateMemory(event)
            is MorvaxControlEvent.UpdateMemoryWithConsent -> handleUpdateMemory(event)
            is MorvaxControlEvent.DeleteMemory -> handleDeleteMemory(event.memoryId)
            MorvaxControlEvent.ClearAllMemory -> handleClearAllMemory()
            MorvaxControlEvent.RefreshSystemInfo -> {
                connectivityMonitor.refresh()
                _uiState.update { it.copy(diagnostics = deviceDiagnostics.capture()) }
            }
            MorvaxControlEvent.DismissNotice -> {
                _uiState.update { it.copy(transientNotice = null) }
            }
        }
    }

    private fun handleSubmitInput() {
        val rawInput = _uiState.value.draftInput.trim()
        if (rawInput.isEmpty() || _uiState.value.isOperationActive) return

        val token = nextOperationToken()
        activeOperationJob?.cancel()
        _uiState.update { it.copy(draftInput = "") }

        activeOperationJob = viewModelScope.launch {
            var shouldReturnIdle = false
            try {
                if (!isCurrentToken(token)) return@launch
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.EXECUTING,
                        isOperationActive = true,
                        statusDetail = "Saving message locally..."
                    )
                }

                val threadId = _uiState.value.preferences.activeThreadId
                val connTag = _uiState.value.connectionMode.name

                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.USER,
                    content = rawInput,
                    activityTag = MorvaxActivityState.EXECUTING.name,
                    connectionTag = connTag
                )

                val localReply = buildHonestLocalResponse(rawInput, _uiState.value.connectionMode)
                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.SYSTEM_LOCAL,
                    content = localReply,
                    activityTag = MorvaxActivityState.SUCCESS.name,
                    connectionTag = connTag
                )

                if (!isCurrentToken(token) || !isActive) return@launch
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.SUCCESS,
                        isOperationActive = false,
                        statusDetail = "Saved to local SQLite"
                    )
                }
                delay(450L)
                shouldReturnIdle = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Save failed: ${t.message ?: "Error"}",
                            transientNotice = "Could not persist message: ${t.message ?: "Database error"}"
                        )
                    }
                }
            } finally {
                if (isCurrentToken(token)) {
                    _uiState.update { state ->
                        if (shouldReturnIdle && state.activityState == MorvaxActivityState.SUCCESS) {
                            state.copy(
                                activityState = MorvaxActivityState.IDLE,
                                isOperationActive = false,
                                statusDetail = "Local Foundation Ready"
                            )
                        } else {
                            state.copy(isOperationActive = false)
                        }
                    }
                }
            }
        }
    }

    private fun buildHonestLocalResponse(input: String, mode: ConnectionMode): String {
        return if (input.equals("/status", ignoreCase = true) ||
            input.equals("/diagnostics", ignoreCase = true)
        ) {
            val diag = deviceDiagnostics.capture()
            _uiState.update { it.copy(diagnostics = diag) }
            buildString {
                appendLine("MORVAX Local Diagnostics (Phase 1)")
                appendLine("• Device: ${diag.manufacturer} ${diag.deviceModel}")
                appendLine("• Android: ${diag.androidVersion} (SDK ${diag.sdkInt})")
                appendLine("• RAM: ${diag.availableRamMb} MB free / ${diag.totalRamMb} MB total")
                appendLine("• ConnectionMode: ${mode.name}")
                appendLine("• PowerSave: ${diag.isPowerSaveMode} | Sys Reduced Motion: ${diag.isSystemReducedMotion}")
                append("• Memory Entries (Consented): ${_uiState.value.memoryItems.size}")
            }
        } else {
            "Message saved to local SQLite storage. MORVAX is currently in Phase 1 (UI & Local Foundation) mode; AI Provider (Phase 2) and System Tools (Phase 3+) will be integrated in upcoming phases. [Connection: ${mode.name}]"
        }
    }

    private fun cancelAndReset(reason: String) {
        val token = nextOperationToken()
        activeOperationJob?.cancel()
        activeOperationJob = null
        if (isCurrentToken(token)) {
            _uiState.update {
                it.copy(
                    activityState = MorvaxActivityState.IDLE,
                    isOperationActive = false,
                    statusDetail = reason
                )
            }
        }
    }

    private fun handleDeleteMessage(messageId: Long) {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active operation to finish.")
            }
            return
        }
        viewModelScope.launch {
            try {
                val threadId = _uiState.value.preferences.activeThreadId
                conversationRepository.deleteMessage(threadId, messageId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Delete message failed",
                        transientNotice = "Failed to delete message: ${t.message ?: "Database error"}"
                    )
                }
            }
        }
    }

    private fun handleClearActiveThread() {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Another operation is currently in progress.")
            }
            return
        }

        val token = nextOperationToken()
        activeOperationJob?.cancel()

        activeOperationJob = viewModelScope.launch {
            try {
                if (!isCurrentToken(token)) return@launch
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.EXECUTING,
                        isOperationActive = true,
                        statusDetail = "Clearing conversation..."
                    )
                }

                val currentThread = _uiState.value.preferences.activeThreadId
                val newThreadId = conversationRepository.clearThread(currentThread)
                preferencesRepository.setActiveThreadId(newThreadId)

                if (isCurrentToken(token) && isActive) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.IDLE,
                            isOperationActive = false,
                            statusDetail = "Conversation cleared",
                            transientNotice = "Conversation history cleared."
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Clear failed: ${t.message ?: "Database error"}",
                            transientNotice = "Failed to clear conversation: ${t.message ?: "Database error"}"
                        )
                    }
                }
            } finally {
                if (isCurrentToken(token) && _uiState.value.isOperationActive) {
                    _uiState.update { it.copy(isOperationActive = false) }
                }
            }
        }
    }

    private fun updatePerformanceProfile(profile: PerformanceProfile) {
        viewModelScope.launch {
            try {
                preferencesRepository.setPerformanceProfile(profile)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Preferences save failed",
                        transientNotice = "Failed to update performance profile: ${t.message ?: "Storage error"}"
                    )
                }
            }
        }
    }

    private fun updateReducedMotion(setting: ReducedMotionSetting) {
        viewModelScope.launch {
            try {
                preferencesRepository.setReducedMotion(setting)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Preferences save failed",
                        transientNotice = "Failed to update reduced motion: ${t.message ?: "Storage error"}"
                    )
                }
            }
        }
    }

    private fun handleCreateMemory(event: MorvaxControlEvent.CreateMemoryWithConsent) {
        if (!event.userConsented) {
            _uiState.update {
                it.copy(transientNotice = "Explicit user consent is required to save memory.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.createMemory(
                    category = MemoryCategory.fromKey(event.category),
                    title = event.title,
                    content = event.content,
                    userConsented = true
                )
                _uiState.update { it.copy(transientNotice = "Memory saved with user consent.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Memory save failed",
                        transientNotice = "Failed to save memory: ${t.message ?: "Database error"}"
                    )
                }
            }
        }
    }

    private fun handleUpdateMemory(event: MorvaxControlEvent.UpdateMemoryWithConsent) {
        if (!event.userConsented) {
            _uiState.update {
                it.copy(transientNotice = "Explicit user consent is required to update memory.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.updateMemory(
                    id = event.id,
                    category = MemoryCategory.fromKey(event.category),
                    title = event.title,
                    content = event.content,
                    userConsented = true
                )
                _uiState.update { it.copy(transientNotice = "Memory updated.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Memory update failed",
                        transientNotice = "Failed to update memory: ${t.message ?: "Database error"}"
                    )
                }
            }
        }
    }

    private fun handleDeleteMemory(memoryId: Long) {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active operation to finish.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.deleteMemory(memoryId)
                _uiState.update { it.copy(transientNotice = "Memory deleted.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Delete memory failed",
                        transientNotice = "Failed to delete memory: ${t.message ?: "Database error"}"
                    )
                }
            }
        }
    }

    private fun handleClearAllMemory() {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active operation to finish.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.clearAllMemory()
                _uiState.update { it.copy(transientNotice = "All consented memory cleared.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Clear memory failed",
                        transientNotice = "Failed to clear all memory: ${t.message ?: "Database error"}"
                    )
                }
            }
        }
    }

    private fun nextOperationToken(): Long {
        activeOperationToken += 1L
        return activeOperationToken
    }

    private fun isCurrentToken(token: Long): Boolean = token == activeOperationToken

    override fun onCleared() {
        activeOperationToken += 1L
        activeOperationJob?.cancel()
        activeOperationJob = null
        super.onCleared()
    }
}