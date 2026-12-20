package com.tuhin118.morvax.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.ai.model.AdapterImplementationStatus
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.ApiKeySlot
import com.tuhin118.morvax.ai.model.KeySlotOutcome
import com.tuhin118.morvax.ai.model.KeySlotStatusSnapshot
import com.tuhin118.morvax.ai.model.OverallProviderAvailability
import com.tuhin118.morvax.ai.model.ProviderDescriptor
import com.tuhin118.morvax.ai.model.ProviderVaultHealth
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting
import com.tuhin118.morvax.core.state.SlotFeedbackUi
import com.tuhin118.morvax.data.model.MemoryCategory
import com.tuhin118.morvax.data.model.MemoryEntry
import com.tuhin118.morvax.ui.components.DarkGlassCard
import com.tuhin118.morvax.ui.components.MorvaxAddIcon
import com.tuhin118.morvax.ui.components.MorvaxCloseIcon
import com.tuhin118.morvax.ui.components.MorvaxDeleteIcon
import com.tuhin118.morvax.ui.components.MorvaxEditIcon
import com.tuhin118.morvax.ui.theme.LocalMorvaxColors
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryLabelStyle
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryValueStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MorvaxSettingsSheet(
    uiState: MorvaxWorkspaceUiState,
    onEvent: (MorvaxControlEvent) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val canMutate = !uiState.isOperationActive
    val providerState = uiState.activeAiProvider
    val snapshot = providerState.activeProviderSnapshot

    var pendingClearSlot by remember { mutableStateOf<ApiKeySlot?>(null) }

    var modelIdDraft by remember { mutableStateOf(providerState.modelId) }
    var connectTimeoutDraft by remember { mutableStateOf(providerState.connectTimeoutMs.toString()) }
    var readTimeoutDraft by remember { mutableStateOf(providerState.readTimeoutMs.toString()) }
    var maxTokensDraft by remember { mutableStateOf(providerState.maxOutputTokens.toString()) }
    var localConfigInputError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(
        providerState.modelId,
        providerState.connectTimeoutMs,
        providerState.readTimeoutMs,
        providerState.maxOutputTokens
    ) {
        modelIdDraft = providerState.modelId
        connectTimeoutDraft = providerState.connectTimeoutMs.toString()
        readTimeoutDraft = providerState.readTimeoutMs.toString()
        maxTokensDraft = providerState.maxOutputTokens.toString()
    }

    var showMemoryEditor by remember { mutableStateOf(false) }
    var editingEntry by remember { mutableStateOf<MemoryEntry?>(null) }
    var confirmClearHistory by remember { mutableStateOf(false) }
    var confirmClearMemory by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surfaceDark,
        contentColor = colors.textPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "MORVAX CONTROL & AI SETTINGS",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.neonGreen
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onDismiss)
                        .semantics { contentDescription = "Close Settings" },
                    contentAlignment = Alignment.Center
                ) {
                    MorvaxCloseIcon(tint = colors.textSecondary)
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 1. Dynamic Provider Registry Section
            SectionLabel("AI PROVIDER REGISTRY")
            Spacer(modifier = Modifier.height(6.dp))
            DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Active Provider: ${providerState.providerDisplayName}",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    providerState.providerDescriptors.forEach { descriptor ->
                        val isActive = descriptor.providerId == providerState.providerIdKey
                        ProviderRegistryRow(
                            descriptor = descriptor,
                            isActive = isActive,
                            enabled = !providerState.isConfigOperationInProgress,
                            onSelect = {
                                onEvent(MorvaxControlEvent.SelectActiveProvider(descriptor.providerId))
                            }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 2. Provider Availability Breakdown Section
            SectionLabel("PROVIDER AVAILABILITY (${providerState.providerIdKey})")
            Spacer(modifier = Modifier.height(6.dp))
            DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    val availability = snapshot?.availability
                    val adapterText = when (availability?.adapterStatus) {
                        AdapterImplementationStatus.IMPLEMENTED_COMPATIBLE -> "Implemented (Compatible)"
                        AdapterImplementationStatus.INCOMPATIBLE_ADAPTER -> "Incompatible Adapter"
                        AdapterImplementationStatus.NOT_IMPLEMENTED -> "Not Implemented"
                        null -> "Checking..."
                    }
                    val vaultHealthText = when (availability?.vaultHealth) {
                        ProviderVaultHealth.HAS_PRESENT_KEY -> "Present (Ready)"
                        ProviderVaultHealth.ALL_SLOTS_MISSING -> "All Slots Missing"
                        ProviderVaultHealth.MASTER_KEY_UNRECOVERABLE -> "Master Key Unrecoverable"
                        ProviderVaultHealth.ALL_CONFIGURED_CORRUPTED -> "Configured Slots Corrupted"
                        ProviderVaultHealth.TEMPORARY_UNAVAILABLE -> "Temporarily Unavailable"
                        null -> providerState.keyStatusLabel
                    }
                    val connText = when (availability?.connectivityStatus ?: uiState.connectionMode) {
                        ConnectionMode.ONLINE -> "ONLINE (Validated)"
                        ConnectionMode.DEGRADED -> "DEGRADED (No Internet)"
                        ConnectionMode.OFFLINE -> "OFFLINE"
                    }
                    val overallText = when (availability?.overallAvailability) {
                        OverallProviderAvailability.READY -> "READY"
                        OverallProviderAvailability.UNAVAILABLE_NOT_IMPLEMENTED -> "UNAVAILABLE (Not Implemented)"
                        OverallProviderAvailability.UNAVAILABLE_INCOMPATIBLE_ADAPTER -> "UNAVAILABLE (Incompatible Adapter)"
                        OverallProviderAvailability.UNAVAILABLE_NO_KEYS -> "UNAVAILABLE (No Keys Saved)"
                        OverallProviderAvailability.UNAVAILABLE_VAULT_ERROR -> "UNAVAILABLE (Vault Error)"
                        OverallProviderAvailability.UNAVAILABLE_OFFLINE_OR_DEGRADED -> "UNAVAILABLE (Offline / Degraded)"
                        null -> "CHECKING"
                    }

                    AvailabilityRow("Adapter Status", adapterText, availability?.adapterStatus == AdapterImplementationStatus.IMPLEMENTED_COMPATIBLE)
                    AvailabilityRow("Vault Health", vaultHealthText, availability?.vaultHealth == ProviderVaultHealth.HAS_PRESENT_KEY)
                    AvailabilityRow("Connectivity", connText, (availability?.connectivityStatus ?: uiState.connectionMode) == ConnectionMode.ONLINE)
                    AvailabilityRow("Overall Availability", overallText, availability?.overallAvailability == OverallProviderAvailability.READY)

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Last Active Slot: ${snapshot?.lastActiveSlot?.displayLabel ?: "None"} | Last Outcome: ${snapshot?.lastRequestOutcome?.name ?: "No request yet"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 3. Three-Key API Management Section (Primary, Backup 1, Backup 2)
            SectionLabel("THREE-KEY API MANAGEMENT (${providerState.providerDisplayName.uppercase()})")
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Requests try Primary first and automatically rotate to Backup 1 or Backup 2 on eligible 401/429/key-restriction failures. Keys are encrypted via Android Keystore.",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))

            val slotSnapshots = mapOf(
                ApiKeySlot.PRIMARY to (snapshot?.primaryStatus ?: KeySlotStatusSnapshot(ApiKeySlot.PRIMARY)),
                ApiKeySlot.BACKUP_1 to (snapshot?.backup1Status ?: KeySlotStatusSnapshot(ApiKeySlot.BACKUP_1)),
                ApiKeySlot.BACKUP_2 to (snapshot?.backup2Status ?: KeySlotStatusSnapshot(ApiKeySlot.BACKUP_2))
            )

            ApiKeySlot.entries.forEach { slot ->
                val slotSnap = slotSnapshots[slot] ?: KeySlotStatusSnapshot(slot)
                ApiKeySlotCard(
                    providerIdKey = providerState.providerIdKey,
                    slot = slot,
                    slotSnapshot = slotSnap,
                    isLastActiveSlot = snapshot?.lastActiveSlot == slot,
                    isAnyKeyOpRunning = providerState.isKeyOperationInProgress,
                    saveSuccessCounter = providerState.slotSaveSuccessCounters[slot] ?: 0L,
                    feedback = providerState.slotFeedbackMessages[slot],
                    onSaveKey = { rawKey ->
                        onEvent(
                            MorvaxControlEvent.SaveProviderApiKey(
                                providerIdKey = providerState.providerIdKey,
                                slot = slot,
                                rawApiKey = rawKey
                            )
                        )
                    },
                    onRequestClear = {
                        pendingClearSlot = slot
                    }
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 4. Model & Request Configuration Section
            SectionLabel("MODEL & REQUEST CONFIGURATION")
            Spacer(modifier = Modifier.height(6.dp))
            DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    OutlinedTextField(
                        value = modelIdDraft,
                        onValueChange = {
                            modelIdDraft = it
                            localConfigInputError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !providerState.isConfigOperationInProgress,
                        singleLine = true,
                        label = { Text("Model ID (${providerState.providerIdKey})", color = colors.textSecondary) },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.neonGreen,
                            unfocusedBorderColor = colors.borderDim,
                            focusedTextColor = colors.textPrimary,
                            unfocusedTextColor = colors.textPrimary
                        )
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Button(
                        onClick = {
                            localConfigInputError = null
                            onEvent(MorvaxControlEvent.UpdateModelId(modelIdDraft))
                        },
                        enabled = modelIdDraft.isNotBlank() && !providerState.isConfigOperationInProgress,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.dimGreen,
                            contentColor = colors.neonGreen
                        )
                    ) {
                        Text("Save Model ID")
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = connectTimeoutDraft,
                            onValueChange = {
                                connectTimeoutDraft = it
                                localConfigInputError = null
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !providerState.isConfigOperationInProgress,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text("Connect (5k-30k ms)", color = colors.textSecondary) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = colors.neonGreen,
                                unfocusedBorderColor = colors.borderDim,
                                focusedTextColor = colors.textPrimary,
                                unfocusedTextColor = colors.textPrimary
                            )
                        )
                        OutlinedTextField(
                            value = readTimeoutDraft,
                            onValueChange = {
                                readTimeoutDraft = it
                                localConfigInputError = null
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !providerState.isConfigOperationInProgress,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text("Read (10k-60k ms)", color = colors.textSecondary) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = colors.neonGreen,
                                unfocusedBorderColor = colors.borderDim,
                                focusedTextColor = colors.textPrimary,
                                unfocusedTextColor = colors.textPrimary
                            )
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            val connectMs = connectTimeoutDraft.trim().toIntOrNull()
                            val readMs = readTimeoutDraft.trim().toIntOrNull()
                            when {
                                connectMs == null || readMs == null -> {
                                    localConfigInputError = "Enter valid integer values for timeouts."
                                }
                                connectMs !in AiBounds.MIN_CONNECT_TIMEOUT_MS..AiBounds.MAX_CONNECT_TIMEOUT_MS -> {
                                    localConfigInputError = "Connect timeout must be between ${AiBounds.MIN_CONNECT_TIMEOUT_MS} and ${AiBounds.MAX_CONNECT_TIMEOUT_MS} ms."
                                }
                                readMs !in AiBounds.MIN_READ_TIMEOUT_MS..AiBounds.MAX_READ_TIMEOUT_MS -> {
                                    localConfigInputError = "Read timeout must be between ${AiBounds.MIN_READ_TIMEOUT_MS} and ${AiBounds.MAX_READ_TIMEOUT_MS} ms."
                                }
                                else -> {
                                    localConfigInputError = null
                                    onEvent(MorvaxControlEvent.UpdateTimeouts(connectMs, readMs))
                                }
                            }
                        },
                        enabled = !providerState.isConfigOperationInProgress,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, colors.borderSubtle)
                    ) {
                        Text("Save Timeouts", color = colors.neonGreen)
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = maxTokensDraft,
                            onValueChange = {
                                maxTokensDraft = it
                                localConfigInputError = null
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !providerState.isConfigOperationInProgress,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = {
                                Text(
                                    "Max Output Tokens (${AiBounds.MIN_OUTPUT_TOKENS}-${AiBounds.MAX_OUTPUT_TOKENS})",
                                    color = colors.textSecondary
                                )
                            },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = colors.neonGreen,
                                unfocusedBorderColor = colors.borderDim,
                                focusedTextColor = colors.textPrimary,
                                unfocusedTextColor = colors.textPrimary
                            )
                        )
                        OutlinedButton(
                            onClick = {
                                val tokens = maxTokensDraft.trim().toIntOrNull()
                                if (tokens == null || tokens !in AiBounds.MIN_OUTPUT_TOKENS..AiBounds.MAX_OUTPUT_TOKENS) {
                                    localConfigInputError = "Max output tokens must be between ${AiBounds.MIN_OUTPUT_TOKENS} and ${AiBounds.MAX_OUTPUT_TOKENS}."
                                } else {
                                    localConfigInputError = null
                                    onEvent(MorvaxControlEvent.UpdateMaxOutputTokens(tokens))
                                }
                            },
                            enabled = !providerState.isConfigOperationInProgress,
                            border = BorderStroke(1.dp, colors.borderSubtle)
                        ) {
                            Text("Save", color = colors.neonGreen)
                        }
                    }

                    localConfigInputError?.let { err ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(err, style = MaterialTheme.typography.bodyMedium, color = colors.errorRed)
                    }

                    providerState.configFeedbackMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (providerState.configFeedbackIsError) colors.errorRed else colors.neonGreen
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 5. Performance Profile Section
            SectionLabel("PERFORMANCE PROFILE")
            Spacer(modifier = Modifier.height(6.dp))
            PerformanceProfile.entries.forEach { profile ->
                val selected = uiState.preferences.performanceProfile == profile
                SelectableOptionCard(
                    title = profile.label,
                    subtitle = profile.description,
                    selected = selected,
                    onClick = { onEvent(MorvaxControlEvent.SelectPerformanceProfile(profile)) }
                )
                Spacer(modifier = Modifier.height(6.dp))
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 6. Reduced Motion Section
            SectionLabel("REDUCED MOTION & ACCESSIBILITY")
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ReducedMotionSetting.entries.forEach { setting ->
                    val selected = uiState.preferences.reducedMotionSetting == setting
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) colors.dimGreen else colors.glassSurface)
                            .border(
                                1.dp,
                                if (selected) colors.neonGreen else colors.borderDim,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable { onEvent(MorvaxControlEvent.SelectReducedMotion(setting)) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = setting.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) colors.neonGreen else colors.textSecondary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 7. Memory Control Center (Explicit Consent CRUD)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                SectionLabel("MEMORY CONTROL CENTER (${uiState.memoryItems.size})")
                Box(
                    modifier = Modifier
                        .height(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (canMutate) colors.dimGreen else colors.glassSurface)
                        .border(
                            1.dp,
                            if (canMutate) colors.neonGreen else colors.borderDim,
                            RoundedCornerShape(10.dp)
                        )
                        .clickable(enabled = canMutate) {
                            editingEntry = null
                            showMemoryEditor = true
                        }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MorvaxAddIcon(
                            tint = if (canMutate) colors.neonGreen else colors.textSecondary,
                            size = 16.dp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Add Memory",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (canMutate) colors.neonGreen else colors.textSecondary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Memories are stored here only with your explicit consent.",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))

            if (uiState.memoryItems.isEmpty()) {
                DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "No consented memory entries stored yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                uiState.memoryItems.forEach { entry ->
                    MemoryEntryCard(
                        entry = entry,
                        enabled = canMutate,
                        onEdit = {
                            editingEntry = entry
                            showMemoryEditor = true
                        },
                        onDelete = {
                            onEvent(MorvaxControlEvent.DeleteMemory(entry.id))
                        }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 8. Local Data Controls
            SectionLabel("LOCAL DATA CONTROLS")
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { confirmClearHistory = true },
                    enabled = canMutate,
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(
                        1.dp,
                        if (canMutate) colors.warningAmber else colors.borderDim
                    )
                ) {
                    Text(
                        "Clear Chat",
                        color = if (canMutate) colors.warningAmber else colors.textSecondary
                    )
                }
                val canClearMemory = uiState.memoryItems.isNotEmpty() && canMutate
                OutlinedButton(
                    onClick = { confirmClearMemory = true },
                    enabled = canClearMemory,
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(
                        1.dp,
                        if (canClearMemory) colors.errorRed else colors.borderDim
                    )
                ) {
                    Text(
                        "Clear Memory",
                        color = if (canClearMemory) colors.errorRed else colors.textSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 9. Device Diagnostics & Capability Status
            SectionLabel("DEVICE DIAGNOSTICS & CAPABILITY STATUS")
            Spacer(modifier = Modifier.height(6.dp))
            DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                val d = uiState.diagnostics
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Model: ${d.manufacturer} ${d.deviceModel}", style = MorvaxTelemetryValueStyle, color = colors.textPrimary)
                    Text("Android: ${d.androidVersion} (SDK ${d.sdkInt})", style = MorvaxTelemetryValueStyle, color = colors.textSecondary)
                    Text("Package: ${d.packageName} • v${d.appVersion}", style = MorvaxTelemetryValueStyle, color = colors.textSecondary)
                    Text("RAM: ${d.availableRamMb} MB free / ${d.totalRamMb} MB total", style = MorvaxTelemetryValueStyle, color = colors.neonGreen)
                    Text("ConnectionMode: ${uiState.connectionMode.name} | PowerSave: ${d.isPowerSaveMode}", style = MorvaxTelemetryValueStyle, color = colors.textSecondary)
                }
            }
        }
    }

    pendingClearSlot?.let { targetSlot ->
        AlertDialog(
            onDismissRequest = { pendingClearSlot = null },
            containerColor = colors.surfaceDark,
            title = {
                Text(
                    text = "Clear ${targetSlot.displayLabel} API Key?",
                    color = colors.textPrimary
                )
            },
            text = {
                Text(
                    text = "This will permanently delete the encrypted ${targetSlot.displayLabel} credential for ${providerState.providerDisplayName} from Android Keystore storage. Other key slots remain untouched.",
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEvent(
                            MorvaxControlEvent.ClearProviderApiKey(
                                providerIdKey = providerState.providerIdKey,
                                slot = targetSlot
                            )
                        )
                        pendingClearSlot = null
                    },
                    enabled = !providerState.isKeyOperationInProgress,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorRed)
                ) { Text("Clear Key", color = colors.textPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearSlot = null }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }

    if (showMemoryEditor) {
        MemoryConsentEditorDialog(
            existing = editingEntry,
            onDismiss = { showMemoryEditor = false },
            onSave = { category, title, content, consented ->
                val target = editingEntry
                if (target == null) {
                    onEvent(
                        MorvaxControlEvent.CreateMemoryWithConsent(
                            category = category.storageKey,
                            title = title,
                            content = content,
                            userConsented = consented
                        )
                    )
                } else {
                    onEvent(
                        MorvaxControlEvent.UpdateMemoryWithConsent(
                            id = target.id,
                            category = category.storageKey,
                            title = title,
                            content = content,
                            userConsented = consented
                        )
                    )
                }
                showMemoryEditor = false
            }
        )
    }

    if (confirmClearHistory) {
        AlertDialog(
            onDismissRequest = { confirmClearHistory = false },
            containerColor = colors.surfaceDark,
            title = { Text("Clear Conversation History?", color = colors.textPrimary) },
            text = {
                Text(
                    "This will permanently delete all messages in the current session via SQLite Cascade Delete.",
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEvent(MorvaxControlEvent.ClearActiveThread)
                        confirmClearHistory = false
                    },
                    enabled = canMutate,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorRed)
                ) { Text("Delete", color = colors.textPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearHistory = false }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }

    if (confirmClearMemory) {
        AlertDialog(
            onDismissRequest = { confirmClearMemory = false },
            containerColor = colors.surfaceDark,
            title = { Text("Clear All Consented Memory?", color = colors.textPrimary) },
            text = {
                Text(
                    "All locally saved memory items will be permanently removed.",
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEvent(MorvaxControlEvent.ClearAllMemory)
                        confirmClearMemory = false
                    },
                    enabled = canMutate,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorRed)
                ) { Text("Clear All", color = colors.textPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearMemory = false }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }
}

@Composable
private fun ProviderRegistryRow(
    descriptor: ProviderDescriptor,
    isActive: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val borderColor = when {
        isActive -> colors.neonGreen
        descriptor.isImplemented -> colors.borderSubtle
        else -> colors.borderDim
    }
    val statusText = if (descriptor.isImplemented) "Implemented" else "Not Implemented"
    val statusColor = if (descriptor.isImplemented) colors.neonGreen else colors.textSecondary

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isActive) colors.glassUserSurface else colors.surfaceDark)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onSelect)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = descriptor.displayName,
                style = MaterialTheme.typography.titleSmall,
                color = if (isActive) colors.neonGreen else colors.textPrimary
            )
            Text(
                text = if (isActive) "Active Provider • $statusText" else statusText,
                style = MaterialTheme.typography.labelSmall,
                color = statusColor
            )
        }
        Text(
            text = if (isActive) "ACTIVE" else if (descriptor.isImplemented) "SELECT" else "LOCKED",
            style = MorvaxTelemetryLabelStyle,
            color = statusColor
        )
    }
}

@Composable
private fun AvailabilityRow(
    label: String,
    value: String,
    isPositive: Boolean
) {
    val colors = LocalMorvaxColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary
        )
        Text(
            text = value,
            style = MorvaxTelemetryValueStyle,
            color = if (isPositive) colors.neonGreen else colors.warningAmber
        )
    }
}

@Composable
private fun ApiKeySlotCard(
    providerIdKey: String,
    slot: ApiKeySlot,
    slotSnapshot: KeySlotStatusSnapshot,
    isLastActiveSlot: Boolean,
    isAnyKeyOpRunning: Boolean,
    saveSuccessCounter: Long,
    feedback: SlotFeedbackUi?,
    onSaveKey: (String) -> Unit,
    onRequestClear: () -> Unit
) {
    val colors = LocalMorvaxColors.current

    // Transient local input state only; never stored in MorvaxWorkspaceUiState or StateFlow.
    var slotDraft by remember(providerIdKey, slot) { mutableStateOf("") }
    var showKeyText by remember(providerIdKey, slot) { mutableStateOf(false) }

    // Clear input field ONLY when save succeeds for this specific slot.
    LaunchedEffect(saveSuccessCounter) {
        if (saveSuccessCounter > 0L) {
            slotDraft = ""
            showKeyText = false
        }
    }

    val vaultStatus = slotSnapshot.vaultStatus
    val statusColor: Color = when (vaultStatus) {
        VaultKeyStatus.PRESENT -> colors.neonGreen
        VaultKeyStatus.MISSING -> colors.warningAmber
        VaultKeyStatus.TEMPORARY_UNAVAILABLE,
        VaultKeyStatus.STORAGE_UNCERTAIN -> colors.warningAmber
        VaultKeyStatus.CORRUPTED,
        VaultKeyStatus.UNRECOVERABLE -> colors.errorRed
    }

    val canSave = slotDraft.isNotBlank() && !isAnyKeyOpRunning
    val canClear = vaultStatus != VaultKeyStatus.MISSING && !isAnyKeyOpRunning

    DarkGlassCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = if (isLastActiveSlot) colors.neonGreen else colors.borderSubtle
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isLastActiveSlot) {
                            "${slot.displayLabel.uppercase()} • LAST ACTIVE"
                        } else {
                            slot.displayLabel.uppercase()
                        },
                        style = MorvaxTelemetryLabelStyle,
                        color = if (isLastActiveSlot) colors.neonGreen else colors.textPrimary
                    )
                    if (slotSnapshot.lastOutcome != KeySlotOutcome.UNTESTED) {
                        Text(
                            text = "Last Outcome: ${slotSnapshot.lastOutcome.name}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.textSecondary
                        )
                    }
                }
                Text(
                    text = vaultStatus.name,
                    style = MorvaxTelemetryLabelStyle,
                    color = statusColor
                )
            }

            if (vaultStatus == VaultKeyStatus.CORRUPTED) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Corrupted encrypted entry is preserved. Confirm Clear below before saving a new key.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.errorRed
                )
            } else if (vaultStatus == VaultKeyStatus.UNRECOVERABLE) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Master key unrecoverable. Clear affected slot entries before re-saving.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.errorRed
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = slotDraft,
                onValueChange = { slotDraft = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isAnyKeyOpRunning,
                singleLine = true,
                label = { Text("${slot.displayLabel} API Key", color = colors.textSecondary) },
                placeholder = {
                    Text(
                        text = when (vaultStatus) {
                            VaultKeyStatus.PRESENT -> "Key Saved (enter new key to replace)"
                            VaultKeyStatus.MISSING -> "Enter ${slot.displayLabel} API key"
                            VaultKeyStatus.CORRUPTED -> "Clear corrupted slot first"
                            VaultKeyStatus.UNRECOVERABLE -> "Clear unrecoverable slot first"
                            VaultKeyStatus.TEMPORARY_UNAVAILABLE,
                            VaultKeyStatus.STORAGE_UNCERTAIN -> "Vault temporarily unavailable"
                        },
                        color = colors.textSecondary
                    )
                },
                visualTransformation = if (showKeyText) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    TextButton(onClick = { showKeyText = !showKeyText }) {
                        Text(
                            text = if (showKeyText) "Hide" else "Show",
                            color = colors.neonGreen
                        )
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.neonGreen,
                    unfocusedBorderColor = colors.borderDim,
                    focusedTextColor = colors.textPrimary,
                    unfocusedTextColor = colors.textPrimary
                )
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { onSaveKey(slotDraft) },
                    enabled = canSave,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.neonGreen,
                        contentColor = colors.deepBackground
                    )
                ) {
                    Text("Save")
                }

                OutlinedButton(
                    onClick = onRequestClear,
                    enabled = canClear,
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(
                        1.dp,
                        if (canClear) colors.errorRed else colors.borderDim
                    )
                ) {
                    Text(
                        text = "Clear",
                        color = if (canClear) colors.errorRed else colors.textSecondary
                    )
                }
            }

            feedback?.let { fb ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = fb.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (fb.isError) colors.errorRed else colors.neonGreen
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    val colors = LocalMorvaxColors.current
    Text(
        text = text,
        style = MorvaxTelemetryLabelStyle,
        color = colors.neonGreen
    )
}

@Composable
private fun SelectableOptionCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    DarkGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        backgroundColor = if (selected) colors.glassUserSurface else colors.glassSurface,
        borderColor = if (selected) colors.neonGreen else colors.borderDim
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) colors.neonGreen else colors.textPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
        }
    }
}

@Composable
private fun MemoryEntryCard(
    entry: MemoryEntry,
    enabled: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.category.displayLabel.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.neonGreen
                    )
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary
                    )
                }
                Row {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = enabled, onClick = onEdit)
                            .semantics { contentDescription = "Edit memory ${entry.title}" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxEditIcon(
                            tint = if (enabled) colors.secondaryGreen else colors.textSecondary
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = enabled, onClick = onDelete)
                            .semantics { contentDescription = "Delete memory ${entry.title}" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxDeleteIcon(
                            tint = if (enabled) colors.errorRed else colors.textSecondary
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = entry.content,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
        }
    }
}

@Composable
private fun MemoryConsentEditorDialog(
    existing: MemoryEntry?,
    onDismiss: () -> Unit,
    onSave: (MemoryCategory, String, String, Boolean) -> Unit
) {
    val colors = LocalMorvaxColors.current
    var category by remember { mutableStateOf(existing?.category ?: MemoryCategory.USER_NOTE) }
    var title by remember { mutableStateOf(existing?.title ?: "") }
    var content by remember { mutableStateOf(existing?.content ?: "") }
    var explicitConsent by remember { mutableStateOf(false) }

    val canSave = title.isNotBlank() && content.isNotBlank() && explicitConsent

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceDark,
        title = {
            Text(
                text = if (existing == null) "Add Consented Memory" else "Update Consented Memory",
                color = colors.neonGreen
            )
        },
        text = {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        val active = category == cat
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) colors.dimGreen else colors.glassSurface)
                                .border(
                                    1.dp,
                                    if (active) colors.neonGreen else colors.borderDim,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { category = cat }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = cat.displayLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) colors.neonGreen else colors.textSecondary
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title", color = colors.textSecondary) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.neonGreen,
                        unfocusedBorderColor = colors.borderDim,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary
                    )
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Memory Content", color = colors.textSecondary) },
                    maxLines = 4,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.neonGreen,
                        unfocusedBorderColor = colors.borderDim,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary
                    )
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { explicitConsent = !explicitConsent },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = explicitConsent,
                        onCheckedChange = { explicitConsent = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = colors.neonGreen,
                            checkmarkColor = colors.deepBackground,
                            uncheckedColor = colors.textSecondary
                        )
                    )
                    Text(
                        text = "I explicitly consent to saving this information in local memory.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textPrimary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(category, title, content, explicitConsent) },
                enabled = canSave,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.neonGreen,
                    contentColor = colors.deepBackground
                )
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = colors.textSecondary)
            }
        }
    )
}
