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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting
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

    // Ephemeral local draft for API Key only; never persisted in ViewModel or UI State.
    var apiKeyDraft by remember { mutableStateOf("") }
    var showApiKeyText by remember { mutableStateOf(false) }
    var confirmClearApiKey by remember { mutableStateOf(false) }

    var modelIdDraft by remember { mutableStateOf(providerState.modelId) }
    var connectTimeoutDraft by remember { mutableStateOf(providerState.connectTimeoutMs.toString()) }
    var readTimeoutDraft by remember { mutableStateOf(providerState.readTimeoutMs.toString()) }
    var maxTokensDraft by remember { mutableStateOf(providerState.maxOutputTokens.toString()) }
    var localConfigInputError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(providerState.apiKeySaveSuccessCounter) {
        if (providerState.apiKeySaveSuccessCounter > 0L) {
            apiKeyDraft = ""
            showApiKeyText = false
        }
    }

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

            // 1. AI PROVIDER CONFIGURATION Section
            SectionLabel("AI PROVIDER CONFIGURATION")
            Spacer(modifier = Modifier.height(6.dp))
            DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "Provider: ${providerState.providerDisplayName}",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.textPrimary
                            )
                            Text(
                                text = providerState.keyStatusDetail,
                                style = MaterialTheme.typography.labelSmall,
                                color = when (providerState.keyStatus) {
                                    VaultKeyStatus.PRESENT -> colors.neonGreen
                                    VaultKeyStatus.MISSING -> colors.warningAmber
                                    else -> colors.errorRed
                                }
                            )
                        }
                        Text(
                            text = providerState.keyStatusLabel.uppercase(),
                            style = MorvaxTelemetryLabelStyle,
                            color = when (providerState.keyStatus) {
                                VaultKeyStatus.PRESENT -> colors.neonGreen
                                VaultKeyStatus.MISSING -> colors.warningAmber
                                else -> colors.errorRed
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    OutlinedTextField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !providerState.isKeyOperationInProgress,
                        singleLine = true,
                        label = { Text("Gemini API Key", color = colors.textSecondary) },
                        placeholder = {
                            Text(
                                text = if (providerState.hasUsableKey) {
                                    "Key Saved (enter new key to replace)"
                                } else {
                                    "Enter Gemini API key"
                                },
                                color = colors.textSecondary
                            )
                        },
                        visualTransformation = if (showApiKeyText) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            TextButton(onClick = { showApiKeyText = !showApiKeyText }) {
                                Text(
                                    text = if (showApiKeyText) "Hide" else "Show",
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
                            onClick = { onEvent(MorvaxControlEvent.SaveApiKey(apiKeyDraft)) },
                            enabled = apiKeyDraft.isNotBlank() && !providerState.isKeyOperationInProgress,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.neonGreen,
                                contentColor = colors.deepBackground
                            )
                        ) {
                            Text(
                                if (providerState.isKeyOperationInProgress) "Saving..." else "Save API Key"
                            )
                        }

                        val canClearKey = providerState.keyStatus != VaultKeyStatus.MISSING &&
                            !providerState.isKeyOperationInProgress
                        OutlinedButton(
                            onClick = { confirmClearApiKey = true },
                            enabled = canClearKey,
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(
                                1.dp,
                                if (canClearKey) colors.errorRed else colors.borderDim
                            )
                        ) {
                            Text(
                                text = "Clear API Key",
                                color = if (canClearKey) colors.errorRed else colors.textSecondary
                            )
                        }
                    }

                    providerState.vaultFeedbackMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (providerState.vaultFeedbackIsError) colors.errorRed else colors.neonGreen
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Model ID Config
                    OutlinedTextField(
                        value = modelIdDraft,
                        onValueChange = {
                            modelIdDraft = it
                            localConfigInputError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !providerState.isConfigOperationInProgress,
                        singleLine = true,
                        label = { Text("Gemini Model ID", color = colors.textSecondary) },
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

                    // Timeouts Config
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

                    // Max Output Tokens Config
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

            // 2. Performance Profile Section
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

            // 3. Reduced Motion Section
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

            // 4. Memory Control Center (Explicit Consent CRUD)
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

            // 5. Local Data Controls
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

            // 6. Device Diagnostics & Phase 2 Capability Status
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
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Active in Phase 2: Gemini AI & Intent Understanding. Inactive: Tools (Phase 3), Shizuku (Phase 4), Voice (Phase 5), Screen Intelligence (Phase 6).",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }
            }
        }
    }

    if (confirmClearApiKey) {
        AlertDialog(
            onDismissRequest = { confirmClearApiKey = false },
            containerColor = colors.surfaceDark,
            title = { Text("Clear Gemini API Key?", color = colors.textPrimary) },
            text = {
                Text(
                    "This will remove the encrypted Gemini API key from Android Keystore storage on this device.",
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEvent(MorvaxControlEvent.ClearApiKey)
                        confirmClearApiKey = false
                    },
                    enabled = !providerState.isKeyOperationInProgress,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorRed)
                ) { Text("Clear Key", color = colors.textPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearApiKey = false }) {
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