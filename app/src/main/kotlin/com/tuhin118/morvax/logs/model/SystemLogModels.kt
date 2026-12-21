package com.tuhin118.morvax.logs.model

enum class SystemLogCategory {
    APP_INIT,
    APP_LIFECYCLE,
    NETWORK_STATE,
    AI_PROVIDER,
    API_REQUEST_META,
    DIAGNOSTICS,
    INTERNAL_ERROR,
    PERMISSION,
    SHIZUKU,
    ACTION_EXECUTION,
    WORKFLOW,
    PLUGIN_EXTENSION,
    SELF_MONITORING,
    SELF_HEALING,
    SELF_EVOLUTION
}

enum class SystemLogSeverity(val levelOrder: Int) {
    DEBUG(0),
    INFO(1),
    WARN(2),
    ERROR(3),
    CRITICAL(4);

    val isCriticalPriority: Boolean
        get() = this == ERROR || this == CRITICAL
}

enum class SystemLogSource(val moduleId: String) {
    MORVAX_APP("MorvaxApp"),
    APP_CONTAINER("AppContainer"),
    CONNECTIVITY_MONITOR("ConnectivityMonitor"),
    WORKSPACE_VIEW_MODEL("WorkspaceViewModel"),
    API_KEY_VAULT("ApiKeyVault"),
    AI_PROVIDER_MANAGER("AiProviderManager"),
    AI_CONFIG_REPO("AiProviderConfigRepository"),
    THREE_KEY_FALLBACK_ENGINE("ThreeKeyFallbackEngine"),
    PROVIDER_REGISTRY("DynamicProviderRegistry"),
    INTENT_ENGINE("IntentUnderstandingEngine"),
    CONVERSATION_REPO("ConversationRepository"),
    MEMORY_REPO("MemoryRepository"),
    PREFERENCES_REPO("PreferencesRepository"),
    DEVICE_DIAGNOSTICS("DeviceDiagnostics"),
    SYSTEM_LOG_MANAGER("SystemLogManager"),
    CAPABILITY_REGISTRY("CAPABILITY_REGISTRY"),
    PACKAGE_VALIDATOR("PACKAGE_VALIDATOR"),
    WORKFLOW_RUNTIME("WORKFLOW_RUNTIME")
}

enum class SystemLogEventCode(
    val code: String,
    val category: SystemLogCategory,
    val defaultSeverity: SystemLogSeverity,
    val staticDescription: String
) {
    APP_INITIALIZED(
        code = "APP_INITIALIZED",
        category = SystemLogCategory.APP_INIT,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Application process initialized."
    ),
    APP_ENTERED_FOREGROUND(
        code = "APP_FOREGROUND",
        category = SystemLogCategory.APP_LIFECYCLE,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Application entered foreground."
    ),
    APP_ENTERED_BACKGROUND(
        code = "APP_BACKGROUND",
        category = SystemLogCategory.APP_LIFECYCLE,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Application entered background."
    ),
    MEMORY_TRIM_SIGNAL(
        code = "MEMORY_TRIM_SIGNAL",
        category = SystemLogCategory.APP_LIFECYCLE,
        defaultSeverity = SystemLogSeverity.WARN,
        staticDescription = "System memory trim pressure observed."
    ),
    NETWORK_STATE_CHANGED(
        code = "NETWORK_STATE_CHANGED",
        category = SystemLogCategory.NETWORK_STATE,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Device connectivity state transitioned."
    ),
    LOCAL_STORES_READY(
        code = "LOCAL_STORES_READY",
        category = SystemLogCategory.APP_INIT,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Local storage and vault status initialized."
    ),
    LOCAL_STORES_INIT_FAILED(
        code = "LOCAL_STORES_INIT_FAILED",
        category = SystemLogCategory.INTERNAL_ERROR,
        defaultSeverity = SystemLogSeverity.CRITICAL,
        staticDescription = "Local foundation database initialization failed."
    ),
    API_KEY_SAVED(
        code = "API_KEY_SAVED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Provider API key saved in encrypted vault."
    ),
    API_KEY_SAVE_FAILED(
        code = "API_KEY_SAVE_FAILED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Provider API key save operation failed."
    ),
    API_KEY_CLEARED(
        code = "API_KEY_CLEARED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Stored provider API key cleared from vault."
    ),
    API_KEY_CLEAR_FAILED(
        code = "API_KEY_CLEAR_FAILED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Failed to clear stored provider API key."
    ),
    VAULT_STATUS_CHANGED(
        code = "VAULT_STATUS_CHANGED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Encrypted key vault usability status changed."
    ),
    API_KEY_FALLBACK_TRIGGERED(
        code = "API_KEY_FALLBACK_TRIGGERED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.WARN,
        staticDescription = "AI request rotated to next configured API key slot."
    ),
    API_KEY_ALL_SLOTS_FAILED(
        code = "API_KEY_ALL_SLOTS_FAILED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "All configured API key slots failed for the request."
    ),
    AI_PROVIDER_SELECTED(
        code = "AI_PROVIDER_SELECTED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Active AI provider selection updated."
    ),
    AI_PROVIDER_UNAVAILABLE(
        code = "AI_PROVIDER_UNAVAILABLE",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.WARN,
        staticDescription = "Requested AI provider adapter is not implemented or incompatible."
    ),
    AI_CONFIG_UPDATED(
        code = "AI_CONFIG_UPDATED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "AI provider configuration updated."
    ),
    AI_CONFIG_UPDATE_FAILED(
        code = "AI_CONFIG_UPDATE_FAILED",
        category = SystemLogCategory.AI_PROVIDER,
        defaultSeverity = SystemLogSeverity.WARN,
        staticDescription = "AI provider configuration update failed."
    ),
    AI_REQUEST_SUCCEEDED(
        code = "AI_REQUEST_SUCCEEDED",
        category = SystemLogCategory.API_REQUEST_META,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Structured AI request completed."
    ),
    AI_REQUEST_FAILED(
        code = "AI_REQUEST_FAILED",
        category = SystemLogCategory.API_REQUEST_META,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Structured AI request failed."
    ),
    AI_REQUEST_BLOCKED_OFFLINE(
        code = "AI_REQUEST_BLOCKED_OFFLINE",
        category = SystemLogCategory.API_REQUEST_META,
        defaultSeverity = SystemLogSeverity.WARN,
        staticDescription = "Cloud AI request skipped while offline or degraded."
    ),
    AI_ACTION_INTENT_GUARDED(
        code = "AI_ACTION_INTENT_GUARDED",
        category = SystemLogCategory.API_REQUEST_META,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Action intent classified and guarded without execution."
    ),
    LOCAL_DIAGNOSTICS_EXECUTED(
        code = "LOCAL_DIAGNOSTICS_EXECUTED",
        category = SystemLogCategory.DIAGNOSTICS,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Local device diagnostics command executed."
    ),
    CONVERSATION_CLEARED(
        code = "CONVERSATION_CLEARED",
        category = SystemLogCategory.DIAGNOSTICS,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Active conversation thread cleared."
    ),
    MEMORY_CONSENT_UPDATED(
        code = "MEMORY_CONSENT_UPDATED",
        category = SystemLogCategory.DIAGNOSTICS,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "User-consented local memory modified."
    ),
    PREFERENCES_UPDATED(
        code = "PREFERENCES_UPDATED",
        category = SystemLogCategory.DIAGNOSTICS,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Application preferences updated."
    ),
    INTERNAL_STORAGE_ERROR(
        code = "INTERNAL_STORAGE_ERROR",
        category = SystemLogCategory.INTERNAL_ERROR,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Local database or preferences storage failure."
    ),
    UNEXPECTED_OPERATION_ERROR(
        code = "UNEXPECTED_OPERATION_ERROR",
        category = SystemLogCategory.INTERNAL_ERROR,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "An unexpected workspace operation error occurred."
    ),
    // Phase C Capability & Workflow Audit Codes
    CAPABILITY_IMPORTED(
        code = "CAPABILITY_IMPORTED",
        category = SystemLogCategory.PLUGIN_EXTENSION,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Capability package imported in pending-approval state."
    ),
    CAPABILITY_REJECTED(
        code = "CAPABILITY_REJECTED",
        category = SystemLogCategory.PLUGIN_EXTENSION,
        defaultSeverity = SystemLogSeverity.WARN,
        staticDescription = "Capability package rejected by validation."
    ),
    CAPABILITY_ACTIVATED(
        code = "CAPABILITY_ACTIVATED",
        category = SystemLogCategory.PLUGIN_EXTENSION,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Capability package activated by user."
    ),
    CAPABILITY_REMOVED(
        code = "CAPABILITY_REMOVED",
        category = SystemLogCategory.PLUGIN_EXTENSION,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Imported capability package removed."
    ),
    CAPABILITY_QUARANTINED(
        code = "CAPABILITY_QUARANTINED",
        category = SystemLogCategory.PLUGIN_EXTENSION,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Capability package quarantined due to integrity mismatch."
    ),
    WORKFLOW_STARTED(
        code = "WORKFLOW_STARTED",
        category = SystemLogCategory.WORKFLOW,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Declarative workflow execution started."
    ),
    WORKFLOW_COMPLETED(
        code = "WORKFLOW_COMPLETED",
        category = SystemLogCategory.WORKFLOW,
        defaultSeverity = SystemLogSeverity.INFO,
        staticDescription = "Declarative workflow execution verified and completed."
    ),
    WORKFLOW_FAILED(
        code = "WORKFLOW_FAILED",
        category = SystemLogCategory.WORKFLOW,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Declarative workflow execution failed or terminated."
    ),
    WORKFLOW_VERIFICATION_FAILED(
        code = "WORKFLOW_VERIFICATION_FAILED",
        category = SystemLogCategory.WORKFLOW,
        defaultSeverity = SystemLogSeverity.ERROR,
        staticDescription = "Declarative workflow failed post-execution verification."
    )
}

enum class LogMetadataKey(val keyName: String) {
    PROVIDER_ID("provider_id"),
    MODEL_ID("model_id"),
    KEY_SLOT("key_slot"),
    ATTEMPT_COUNT("attempt_count"),
    SLOTS_INSPECTED("slots_inspected"),
    ADAPTER_STATUS("adapter_status"),
    HTTP_STATUS("http_status"),
    ERROR_TYPE("error_type"),
    INTENT_TYPE("intent_type"),
    VAULT_STATUS("vault_status"),
    VAULT_ERROR("vault_error"),
    CONNECTION_MODE("connection_mode"),
    PREVIOUS_MODE("previous_mode"),
    TRIM_LEVEL("trim_level"),
    RAM_FREE_MB("ram_free_mb"),
    RAM_TOTAL_MB("ram_total_mb"),
    SDK_INT("sdk_int"),
    DURATION_MS("duration_ms"),
    COMMAND_TYPE("command_type"),
    CONFIG_FIELD("config_field"),
    ITEM_COUNT("item_count"),
    REQUIRES_CLARIFICATION("requires_clarification"),
    CAPABILITY_ID("capability_id"),
    PACKAGE_VERSION("package_version"),
    STEP_COUNT("step_count"),
    WORKFLOW_STATE("workflow_state"),
    FAILURE_CODE("failure_code"),
    RUN_ID("run_id")
}

sealed interface LogScalar {
    data class Text(val value: String) : LogScalar
    data class IntVal(val value: Int) : LogScalar
    data class LongVal(val value: Long) : LogScalar
    data class DoubleVal(val value: Double) : LogScalar
    data class BoolVal(val value: Boolean) : LogScalar
}

data class PendingSystemLog(
    val eventUuid: String,
    val timestampMs: Long,
    val category: SystemLogCategory,
    val severity: SystemLogSeverity,
    val eventSource: String,
    val eventCode: String,
    val shortDescription: String,
    val safeMetadataJson: String?,
    val clearEpoch: Long = 0L
)

data class SystemLogEntry(
    val id: Long,
    val eventUuid: String,
    val timestampMs: Long,
    val category: SystemLogCategory,
    val severity: SystemLogSeverity,
    val eventSource: String,
    val eventCode: String,
    val shortDescription: String,
    val safeMetadataJson: String?
)

enum class LogEnqueueResult {
    QUEUED,
    REJECTED_SANITIZATION,
    DROPPED_QUEUE_FULL,
    FAILED_INACTIVE
}

data class SystemLogStats(
    val persistedRecentCount: Int,
    val droppedNormalCount: Long,
    val droppedCriticalCount: Long,
    val rejectedSanitizationCount: Long,
    val dbWriteFailureCount: Long
)
