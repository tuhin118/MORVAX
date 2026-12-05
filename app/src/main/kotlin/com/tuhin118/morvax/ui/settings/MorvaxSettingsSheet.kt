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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
                    text = "MORVAX CONTROL & MEMORY",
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
                text = "কেবল আপনার স্পষ্ট অনুমোদন (Explicit Consent) নিয়েই এখানে মেমোরি সংরক্ষিত হয়।",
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
                        text = "Inactive in Phase 1: Cloud AI (Phase 2), Tools (Phase 3), Shizuku (Phase 4), Voice (Phase 5), Screen Intelligence (Phase 6).",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }
            }
        }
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
                        text = "আমি স্পষ্টভাবে এই তথ্যটি লোকাল মেমোরিতে সংরক্ষণের অনুমতি দিচ্ছি।",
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
