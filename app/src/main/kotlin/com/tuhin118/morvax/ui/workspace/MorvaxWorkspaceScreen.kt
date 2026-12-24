package com.tuhin118.morvax.ui.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CapabilityStatus
import com.tuhin118.morvax.capability.model.WorkflowRunState
import com.tuhin118.morvax.capability.model.WorkflowSuggestion
import com.tuhin118.morvax.core.state.AiErrorUiState
import com.tuhin118.morvax.core.state.IntentUiSnapshot
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.data.model.MessageRole
import com.tuhin118.morvax.ui.capability.CapabilityManagerSheet
import com.tuhin118.morvax.ui.capability.CloudConsentPayloadDialog
import com.tuhin118.morvax.ui.components.DarkGlassCard
import com.tuhin118.morvax.ui.components.MessageBubbleCard
import com.tuhin118.morvax.ui.components.MorvaxAiCoreStage
import com.tuhin118.morvax.ui.components.MorvaxSendIcon
import com.tuhin118.morvax.ui.components.MorvaxStopIcon
import com.tuhin118.morvax.ui.components.TopTelemetryBar
import com.tuhin118.morvax.ui.settings.MorvaxSettingsSheet
import com.tuhin118.morvax.ui.theme.LocalMorvaxColors
import com.tuhin118.morvax.ui.theme.LocalMorvaxMotionConfig
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryLabelStyle
import com.tuhin118.morvax.workflow.runtime.WorkflowRunUiSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MorvaxWorkspaceScreen(
    uiState: MorvaxWorkspaceUiState,
    onEvent: (MorvaxControlEvent) -> Unit
) {
    val colors = LocalMorvaxColors.current
    val motionConfig = LocalMorvaxMotionConfig.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var showSettingsSheet by remember { mutableStateOf(false) }
    var showCapabilitySheet by remember { mutableStateOf(false) }

    val jsonPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            when (val readResult = readBoundedPackageUri(context, uri)) {
                is BoundedUriReadResult.Success -> {
                    onEvent(MorvaxControlEvent.ImportCapabilityBytes(readResult.bytes))
                }
                is BoundedUriReadResult.Error -> {
                    onEvent(MorvaxControlEvent.ReportCapabilityImportReadError(readResult.message))
                }
            }
        }
    }

    val isKeyboardOpen = WindowInsets.isImeVisible
    val hasMessages by remember(uiState.messages) {
        derivedStateOf { uiState.messages.isNotEmpty() }
    }
    val compactCore = isKeyboardOpen || hasMessages

    LaunchedEffect(uiState.messages.size) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    LaunchedEffect(uiState.transientNotice) {
        val notice = uiState.transientNotice
        if (!notice.isNullOrBlank()) {
            Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
            onEvent(MorvaxControlEvent.DismissNotice)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        colors.dimGreen.copy(alpha = 0.28f),
                        colors.deepBackground,
                        colors.pureBlack
                    )
                )
            )
            .safeDrawingPadding()
            .imePadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopTelemetryBar(
                connectionMode = uiState.connectionMode,
                profileLabel = "${uiState.activeAiProvider.providerIdKey} • ${motionConfig.effectiveProfile.name}",
                onOpenSettings = {
                    onEvent(MorvaxControlEvent.RefreshSystemInfo)
                    showSettingsSheet = true
                }
            )

            CapabilityQuickStrip(
                totalCount = uiState.capabilityState.capabilities.size,
                activeCount = uiState.capabilityState.capabilities.count { it.status == CapabilityStatus.ACTIVE },
                isWorkflowRunning = uiState.capabilityState.activeRun.isActive,
                onOpenCapabilities = { showCapabilitySheet = true }
            )

            MorvaxAiCoreStage(
                activityState = uiState.activityState,
                connectionMode = uiState.connectionMode,
                statusDetail = uiState.statusDetail,
                compact = compactCore
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (uiState.messages.isEmpty()) {
                    EmptyWorkspaceWelcomeCard(
                        hasUsableKey = uiState.activeAiProvider.hasUsableKey,
                        providerName = uiState.activeAiProvider.providerDisplayName,
                        modelId = uiState.activeAiProvider.modelId,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp)
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        items(
                            items = uiState.messages,
                            key = { it.id },
                            contentType = { it.role }
                        ) { message ->
                            Column(modifier = Modifier.fillMaxWidth()) {
                                if (message.role == MessageRole.ASSISTANT_AI) {
                                    Text(
                                        text = "${message.activityTag} • AI",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.neonGreen,
                                        modifier = Modifier.padding(start = 16.dp, top = 4.dp)
                                    )
                                }
                                MessageBubbleCard(
                                    message = message,
                                    onCopy = { text ->
                                        copyToClipboard(context, text)
                                    },
                                    onDelete = { id ->
                                        onEvent(MorvaxControlEvent.DeleteMessage(id))
                                    }
                                )
                            }
                        }
                    }
                }
            }

            val activeWorkflow = uiState.capabilityState.activeRun
            if (activeWorkflow.runId != null && activeWorkflow.isActive) {
                ActiveWorkflowStatusBanner(
                    snapshot = activeWorkflow,
                    onCancel = { onEvent(MorvaxControlEvent.CancelActiveWorkflow) },
                    onInspect = { showCapabilitySheet = true }
                )
            }

            uiState.capabilityState.pendingChatSuggestion?.let { suggestion ->
                WorkflowSuggestionBanner(
                    suggestion = suggestion,
                    onReviewAndRun = {
                        showCapabilitySheet = true
                        onEvent(MorvaxControlEvent.RequestRunCapability(suggestion.capabilityId))
                    },
                    onDismiss = { onEvent(MorvaxControlEvent.DismissChatSuggestion) }
                )
            }

            uiState.activeClarificationPrompt?.let { prompt ->
                ClarificationBanner(
                    prompt = prompt,
                    intentSnapshot = uiState.lastIntentSnapshot,
                    onDismiss = { onEvent(MorvaxControlEvent.ClearClarificationState) }
                )
            }

            uiState.aiErrorState?.let { errorState ->
                AiErrorBanner(
                    error = errorState,
                    onDismiss = { onEvent(MorvaxControlEvent.DismissAiError) }
                )
            }

            UnifiedInputDock(
                draftText = uiState.draftInput,
                isOperationActive = uiState.isOperationActive,
                onTextChange = { onEvent(MorvaxControlEvent.UpdateDraftInput(it)) },
                onSend = { onEvent(MorvaxControlEvent.SubmitInput) },
                onCancel = { onEvent(MorvaxControlEvent.CancelActiveOperation) }
            )
        }

        if (showSettingsSheet) {
            MorvaxSettingsSheet(
                uiState = uiState,
                onEvent = onEvent,
                onDismiss = { showSettingsSheet = false }
            )
        }

        if (showCapabilitySheet) {
            CapabilityManagerSheet(
                uiState = uiState,
                onEvent = onEvent,
                onPickJsonFile = {
                    jsonPickerLauncher.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream")
                    )
                },
                onDismiss = { showCapabilitySheet = false }
            )
        } else {
            uiState.capabilityState.activeRun.pendingCloudConsent?.let { cloudReq ->
                CloudConsentPayloadDialog(
                    request = cloudReq,
                    onApprove = { grant ->
                        onEvent(MorvaxControlEvent.ApprovePendingCloudConsent(grant))
                    },
                    onDecline = {
                        onEvent(
                            MorvaxControlEvent.DeclinePendingCloudConsent(
                                runId = cloudReq.runId,
                                stepId = cloudReq.stepId
                            )
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun CapabilityQuickStrip(
    totalCount: Int,
    activeCount: Int,
    isWorkflowRunning: Boolean,
    onOpenCapabilities: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.glassSurface)
            .border(
                width = 1.dp,
                color = if (isWorkflowRunning) colors.accentCyan else colors.borderDim,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onOpenCapabilities)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (isWorkflowRunning) "WORKFLOW ACTIVE" else "CAPABILITIES",
            style = MorvaxTelemetryLabelStyle,
            color = if (isWorkflowRunning) colors.accentCyan else colors.neonGreen
        )
        Text(
            text = "$activeCount/$totalCount ACTIVE",
            style = MaterialTheme.typography.labelSmall,
            color = colors.textSecondary
        )
    }
}

@Composable
private fun ActiveWorkflowStatusBanner(
    snapshot: WorkflowRunUiSnapshot,
    onCancel: () -> Unit,
    onInspect: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val isAwaitingApproval = snapshot.state == WorkflowRunState.AWAITING_APPROVAL
    val borderColor = if (isAwaitingApproval) colors.warningAmber else colors.accentCyan
    DarkGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clickable(onClick = onInspect),
        borderColor = borderColor
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${snapshot.capabilityName ?: snapshot.capabilityId} • ${snapshot.state.name}",
                    style = MorvaxTelemetryLabelStyle,
                    color = borderColor
                )
                Text(
                    text = "Step ${snapshot.currentStepIndex} of ${snapshot.totalSteps}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textSecondary
                )
            }
            TextButton(onClick = onCancel) {
                Text("Cancel", color = colors.errorRed)
            }
        }
    }
}

@Composable
private fun WorkflowSuggestionBanner(
    suggestion: WorkflowSuggestion,
    onReviewAndRun: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    DarkGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        borderColor = colors.neonGreen
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = "CAPABILITY: ${suggestion.capabilityName}",
                style = MorvaxTelemetryLabelStyle,
                color = colors.neonGreen
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = suggestion.reason,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Dismiss", color = colors.textSecondary)
                }
                Spacer(modifier = Modifier.width(6.dp))
                Button(
                    onClick = onReviewAndRun,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.neonGreen,
                        contentColor = colors.deepBackground
                    )
                ) {
                    Text("Review")
                }
            }
        }
    }
}

@Composable
private fun EmptyWorkspaceWelcomeCard(
    hasUsableKey: Boolean,
    providerName: String,
    modelId: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalMorvaxColors.current
    DarkGlassCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "MORVAX",
                style = MorvaxTelemetryLabelStyle,
                color = colors.neonGreen
            )
            Spacer(modifier = Modifier.height(6.dp))
            val statusSummary = if (hasUsableKey) {
                "$providerName ($modelId) ready. Use /status for diagnostics or open Capabilities to run workflows."
            } else {
                "Configure an API key in Settings, or run local diagnostics from Capabilities."
            }
            Text(
                text = statusSummary,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
        }
    }
}

@Composable
private fun ClarificationBanner(
    prompt: String,
    intentSnapshot: IntentUiSnapshot?,
    onDismiss: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val confidenceText = intentSnapshot?.let {
        String.format(Locale.US, "%.2f", it.confidence)
    }
    DarkGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        borderColor = colors.warningAmber,
        backgroundColor = colors.glassSurface
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val label = if (intentSnapshot != null) {
                    "CLARIFICATION • ${intentSnapshot.intentType.name} ($confidenceText)"
                } else {
                    "CLARIFICATION NEEDED"
                }
                Text(
                    text = label,
                    style = MorvaxTelemetryLabelStyle,
                    color = colors.warningAmber
                )
                TextButton(onClick = onDismiss) {
                    Text("Dismiss", color = colors.textSecondary)
                }
            }
            Text(
                text = prompt,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary
            )
        }
    }
}

@Composable
private fun AiErrorBanner(
    error: AiErrorUiState,
    onDismiss: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val httpSuffix = error.httpStatusCode?.let { " • HTTP $it" } ?: ""
    DarkGlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        borderColor = colors.errorRed,
        backgroundColor = colors.glassSurface
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${error.errorType.name}$httpSuffix",
                    style = MorvaxTelemetryLabelStyle,
                    color = colors.errorRed
                )
                TextButton(onClick = onDismiss) {
                    Text("Dismiss", color = colors.textSecondary)
                }
            }
            Text(
                text = error.userMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary
            )
        }
    }
}

@Composable
private fun UnifiedInputDock(
    draftText: String,
    isOperationActive: Boolean,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val canSend = draftText.isNotBlank() && !isOperationActive
    val isOverLimit = draftText.length > AiBounds.MAX_USER_INPUT_CHARS

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        color = colors.glassSurface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, if (isOverLimit) colors.errorRed else colors.borderSubtle)
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom
            ) {
                OutlinedTextField(
                    value = draftText,
                    onValueChange = onTextChange,
                    modifier = Modifier.weight(1f),
                    enabled = !isOperationActive,
                    maxLines = 4,
                    placeholder = {
                        Text(
                            text = "Command or /status...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary
                        )
                    },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.textPrimary),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = if (isOverLimit) colors.errorRed else colors.neonGreen,
                        unfocusedBorderColor = if (isOverLimit) colors.errorRed else colors.borderDim,
                        cursorColor = colors.neonGreen,
                        focusedContainerColor = colors.surfaceDark,
                        unfocusedContainerColor = colors.surfaceDark
                    ),
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(modifier = Modifier.width(8.dp))

                if (isOperationActive) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.errorRed.copy(alpha = 0.22f))
                            .border(1.dp, colors.errorRed, RoundedCornerShape(14.dp))
                            .clickable(onClick = onCancel)
                            .semantics { contentDescription = "Cancel active operation" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxStopIcon(tint = colors.errorRed)
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (canSend) colors.neonGreen else colors.dimGreen.copy(alpha = 0.4f)
                            )
                            .border(
                                width = 1.dp,
                                color = if (canSend) colors.neonGreen else colors.borderDim,
                                shape = RoundedCornerShape(14.dp)
                            )
                            .clickable(enabled = canSend, onClick = onSend)
                            .semantics { contentDescription = "Send message" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxSendIcon(
                            tint = if (canSend) colors.deepBackground else colors.textSecondary
                        )
                    }
                }
            }

            if (draftText.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${draftText.length} / ${AiBounds.MAX_USER_INPUT_CHARS}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isOverLimit) colors.errorRed else colors.textSecondary,
                    modifier = Modifier.align(Alignment.End)
                )
            }
        }
    }
}

private sealed interface BoundedUriReadResult {
    data class Success(val bytes: ByteArray) : BoundedUriReadResult
    data class Error(val message: String) : BoundedUriReadResult
}

private suspend fun readBoundedPackageUri(
    context: Context,
    uri: Uri
): BoundedUriReadResult = withContext(Dispatchers.IO) {
    try {
        val stream = context.contentResolver.openInputStream(uri)
            ?: return@withContext BoundedUriReadResult.Error("Unable to open selected file.")

        stream.use { input ->
            val buffer = ByteArray(4096)
            val output = ByteArrayOutputStream()
            var totalBytes = 0
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                totalBytes += read
                if (totalBytes > CapabilityBounds.MAX_PACKAGE_BYTES) {
                    return@withContext BoundedUriReadResult.Error(
                        "Selected package exceeds the ${CapabilityBounds.MAX_PACKAGE_BYTES / 1024} KB limit."
                    )
                }
                output.write(buffer, 0, read)
            }
            val bytes = output.toByteArray()
            if (bytes.isEmpty()) {
                BoundedUriReadResult.Error("Selected file is empty.")
            } else {
                BoundedUriReadResult.Success(bytes)
            }
        }
    } catch (_: SecurityException) {
        BoundedUriReadResult.Error("Permission denied reading selected file.")
    } catch (_: IOException) {
        BoundedUriReadResult.Error("I/O error reading selected file.")
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (clipboard != null) {
        clipboard.setPrimaryClip(ClipData.newPlainText("MORVAX Message", text))
        Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }
}
