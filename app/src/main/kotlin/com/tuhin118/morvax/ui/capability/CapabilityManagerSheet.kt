package com.tuhin118.morvax.ui.capability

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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.capability.model.ApprovalScope
import com.tuhin118.morvax.capability.model.CapabilitySource
import com.tuhin118.morvax.capability.model.CapabilityStatus
import com.tuhin118.morvax.capability.model.CapabilitySummary
import com.tuhin118.morvax.capability.model.CloudConsentGrant
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.ParameterSpec
import com.tuhin118.morvax.capability.model.PendingCloudConsentRequest
import com.tuhin118.morvax.capability.model.SkillManifest
import com.tuhin118.morvax.capability.model.WorkflowManifest
import com.tuhin118.morvax.capability.model.WorkflowRunState
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.core.state.PendingWorkflowRunConfirmationUi
import com.tuhin118.morvax.ui.components.DarkGlassCard
import com.tuhin118.morvax.ui.components.MorvaxAddIcon
import com.tuhin118.morvax.ui.components.MorvaxCloseIcon
import com.tuhin118.morvax.ui.components.MorvaxDeleteIcon
import com.tuhin118.morvax.ui.theme.LocalMorvaxColors
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryLabelStyle
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryValueStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CapabilityManagerSheet(
    uiState: MorvaxWorkspaceUiState,
    onEvent: (MorvaxControlEvent) -> Unit,
    onPickJsonFile: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val capState = uiState.capabilityState

    var pendingRemoveCapability by remember { mutableStateOf<CapabilitySummary?>(null) }
    var pendingInputEntryCapability by remember { mutableStateOf<CapabilitySummary?>(null) }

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
                    text = "CAPABILITIES & WORKFLOWS",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.neonGreen
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onDismiss)
                        .semantics { contentDescription = "Close Capability Manager" },
                    contentAlignment = Alignment.Center
                ) {
                    MorvaxCloseIcon(tint = colors.textSecondary)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 1. JSON Package Import Card
            DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "IMPORT PACKAGE (JSON)",
                                style = MorvaxTelemetryLabelStyle,
                                color = colors.neonGreen
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "JSON manifests up to 64 KB. Imported capabilities start in PENDING_APPROVAL.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textSecondary
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = onPickJsonFile,
                            enabled = !capState.isImporting,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.neonGreen,
                                contentColor = colors.deepBackground
                            )
                        ) {
                            MorvaxAddIcon(tint = colors.deepBackground, size = 16.dp)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (capState.isImporting) "Importing..." else "Import")
                        }
                    }

                    capState.feedbackMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (capState.feedbackIsError) colors.errorRed else colors.neonGreen,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { onEvent(MorvaxControlEvent.DismissCapabilityFeedback) }) {
                                Text("OK", color = colors.textSecondary)
                            }
                        }
                    }
                }
            }

            // 2. Active Workflow Run Status & Cancel Banner
            val activeRun = capState.activeRun
            if (activeRun.runId != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "WORKFLOW EXECUTION",
                    style = MorvaxTelemetryLabelStyle,
                    color = colors.neonGreen
                )
                Spacer(modifier = Modifier.height(6.dp))
                val runColor = when (activeRun.state) {
                    WorkflowRunState.COMPLETED -> colors.neonGreen
                    WorkflowRunState.RUNNING,
                    WorkflowRunState.VALIDATING,
                    WorkflowRunState.VERIFYING,
                    WorkflowRunState.CREATED -> colors.accentCyan
                    WorkflowRunState.AWAITING_APPROVAL,
                    WorkflowRunState.CANCELLED,
                    WorkflowRunState.TIMED_OUT -> colors.warningAmber
                    WorkflowRunState.VERIFICATION_FAILED,
                    WorkflowRunState.FAILED,
                    WorkflowRunState.INTERRUPTED_ON_CRASH -> colors.errorRed
                }
                DarkGlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = runColor
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = activeRun.capabilityName ?: activeRun.capabilityId.orEmpty(),
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.textPrimary
                            )
                            Text(
                                text = activeRun.state.name,
                                style = MorvaxTelemetryLabelStyle,
                                color = runColor
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Step ${activeRun.currentStepIndex} / ${activeRun.totalSteps}" +
                                (activeRun.currentStepId?.let { " ($it)" } ?: ""),
                            style = MorvaxTelemetryValueStyle,
                            color = colors.textSecondary
                        )
                        activeRun.outputSummary?.let { out ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = out,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textPrimary
                            )
                        }
                        activeRun.failureMessage?.let { fail ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "${activeRun.failureCode?.name ?: "ERROR"}: $fail",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.errorRed
                            )
                        }
                        if (activeRun.isActive) {
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = { onEvent(MorvaxControlEvent.CancelActiveWorkflow) },
                                border = BorderStroke(1.dp, colors.errorRed),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Cancel Workflow", color = colors.errorRed)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 3. Installed Capabilities List
            Text(
                text = "INSTALLED (${capState.capabilities.size})",
                style = MorvaxTelemetryLabelStyle,
                color = colors.neonGreen
            )
            Spacer(modifier = Modifier.height(6.dp))

            capState.capabilities.forEach { cap ->
                CapabilityItemCard(
                    cap = cap,
                    isWorkflowRunning = activeRun.isActive,
                    onActivate = { onEvent(MorvaxControlEvent.ActivateCapability(cap.id)) },
                    onDisable = { onEvent(MorvaxControlEvent.DisableCapability(cap.id)) },
                    onRun = {
                        val specs = extractInputSpecs(cap)
                        if (specs.isEmpty()) {
                            onEvent(MorvaxControlEvent.RequestRunCapability(cap.id, emptyMap()))
                        } else {
                            pendingInputEntryCapability = cap
                        }
                    },
                    onRequestRemove = { pendingRemoveCapability = cap }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            // 4. Recent Execution History (No sensitive payloads)
            if (capState.recentRuns.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "RECENT RUNS (${capState.recentRuns.size})",
                    style = MorvaxTelemetryLabelStyle,
                    color = colors.neonGreen
                )
                Spacer(modifier = Modifier.height(6.dp))
                capState.recentRuns.take(8).forEach { run ->
                    DarkGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${run.capabilityId} v${run.packageVersion}",
                                    style = MorvaxTelemetryValueStyle,
                                    color = colors.textPrimary
                                )
                                Text(
                                    text = "Steps ${run.currentStepIndex}/${run.totalSteps}" +
                                        (run.failureCode?.let { " • ${it.name}" } ?: ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.textSecondary
                                )
                            }
                            Text(
                                text = run.state.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = when (run.state) {
                                    WorkflowRunState.COMPLETED -> colors.neonGreen
                                    WorkflowRunState.CANCELLED,
                                    WorkflowRunState.TIMED_OUT -> colors.warningAmber
                                    else -> colors.errorRed
                                }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }
        }
    }

    // Upgrade Confirmation Dialog
    capState.pendingUpgrade?.let { upgrade ->
        AlertDialog(
            onDismissRequest = { onEvent(MorvaxControlEvent.CancelPendingUpgrade) },
            containerColor = colors.surfaceDark,
            title = { Text("Upgrade Package?", color = colors.neonGreen) },
            text = {
                Text(
                    text = "Update '${upgrade.capabilityId}' from v${upgrade.currentVersion} to v${upgrade.newVersion}?\n\n" +
                        "Existing approvals will be cleared and the new version will require activation.",
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = { onEvent(MorvaxControlEvent.ConfirmPendingUpgrade) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.neonGreen,
                        contentColor = colors.deepBackground
                    )
                ) { Text("Upgrade") }
            },
            dismissButton = {
                TextButton(onClick = { onEvent(MorvaxControlEvent.CancelPendingUpgrade) }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }

    // Remove Confirmation Dialog
    pendingRemoveCapability?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingRemoveCapability = null },
            containerColor = colors.surfaceDark,
            title = { Text("Remove ${target.name}?", color = colors.textPrimary) },
            text = {
                Text(
                    text = "Removes '${target.id}' (v${target.version}) and its stored approvals.",
                    color = colors.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEvent(MorvaxControlEvent.RemoveCapability(target.id))
                        pendingRemoveCapability = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorRed)
                ) { Text("Remove", color = colors.textPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoveCapability = null }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            }
        )
    }

    // Parameter Entry Dialog (if Skill/Workflow declares inputs)
    pendingInputEntryCapability?.let { cap ->
        WorkflowInputDialog(
            capability = cap,
            onDismiss = { pendingInputEntryCapability = null },
            onSubmit = { inputs ->
                onEvent(MorvaxControlEvent.RequestRunCapability(cap.id, inputs))
                pendingInputEntryCapability = null
            }
        )
    }

    // Pre-run Workflow Confirmation + Permissions + Cloud Disclosure Dialog
    capState.pendingRunConfirmation?.let { confirmUi ->
        WorkflowRunConsentDialog(
            confirmUi = confirmUi,
            onConfirm = { scope, cloudConsented ->
                onEvent(
                    MorvaxControlEvent.ConfirmPendingWorkflowRun(
                        approvalScope = scope,
                        cloudConsentGranted = cloudConsented
                    )
                )
            },
            onCancel = { onEvent(MorvaxControlEvent.CancelPendingWorkflowRun) }
        )
    }

    // Pre-dispatch Exact Untruncated Payload Cloud Consent Dialog
    capState.activeRun.pendingCloudConsent?.let { cloudReq ->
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

@Composable
fun CloudConsentPayloadDialog(
    request: PendingCloudConsentRequest,
    onApprove: (CloudConsentGrant) -> Unit,
    onDecline: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    var confirmed by remember(request.runId, request.stepId, request.payloadSha256) {
        mutableStateOf(false)
    }

    AlertDialog(
        onDismissRequest = onDecline,
        containerColor = colors.surfaceDark,
        title = {
            Text(
                text = "Approve Cloud AI Transfer",
                color = colors.warningAmber
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "${request.capabilityName} (${request.capabilityId} v${request.capabilityVersion})",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.textPrimary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Provider: ${request.providerDisplayName} (${request.modelId})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary
                )
                Text(
                    text = "Run: ${request.runId.take(8)} • Step: ${request.stepId}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textSecondary
                )
                Text(
                    text = "Package SHA-256: ${request.capabilitySha256.take(16)}...",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textSecondary
                )
                Text(
                    text = "Payload: ${request.payloadBytes} bytes • SHA-256: ${request.payloadSha256.take(16)}...",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.accentCyan
                )
                Text(
                    text = "Fields: ${if (request.dataFieldsIncluded.isEmpty()) "None" else request.dataFieldsIncluded.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textSecondary
                )

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "TRUSTED SYSTEM INSTRUCTION",
                    style = MorvaxTelemetryLabelStyle,
                    color = colors.neonGreen
                )
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 110.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.deepBackground)
                        .border(1.dp, colors.borderDim, RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp)
                ) {
                    Text(
                        text = request.exactSystemInstructionSummary,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "EXACT FULL USER PAYLOAD",
                    style = MorvaxTelemetryLabelStyle,
                    color = colors.warningAmber
                )
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.deepBackground)
                        .border(1.dp, colors.warningAmber.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp)
                ) {
                    Text(
                        text = request.exactFullUserPayload,
                        style = MorvaxTelemetryValueStyle,
                        color = colors.textPrimary
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { confirmed = !confirmed },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = confirmed,
                        onCheckedChange = { confirmed = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = colors.neonGreen,
                            checkmarkColor = colors.deepBackground,
                            uncheckedColor = colors.textSecondary
                        )
                    )
                    Text(
                        text = "Approve sending this exact payload to ${request.providerDisplayName} (${request.modelId}) for this step.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textPrimary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onApprove(
                        CloudConsentGrant(
                            runId = request.runId,
                            stepId = request.stepId,
                            capabilityId = request.capabilityId,
                            capabilityVersion = request.capabilityVersion,
                            capabilitySha256 = request.capabilitySha256,
                            providerIdKey = request.providerIdKey,
                            modelId = request.modelId,
                            payloadSha256 = request.payloadSha256,
                            memoryContentConsented = request.includesPersonalMemory
                        )
                    )
                },
                enabled = confirmed,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.neonGreen,
                    contentColor = colors.deepBackground
                )
            ) {
                Text("Approve & Send")
            }
        },
        dismissButton = {
            TextButton(onClick = onDecline) {
                Text("Decline", color = colors.errorRed)
            }
        }
    )
}

@Composable
private fun CapabilityItemCard(
    cap: CapabilitySummary,
    isWorkflowRunning: Boolean,
    onActivate: () -> Unit,
    onDisable: () -> Unit,
    onRun: () -> Unit,
    onRequestRemove: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val isBuiltIn = cap.source == CapabilitySource.BUILT_IN

    val statusColor = when (cap.status) {
        CapabilityStatus.ACTIVE -> colors.neonGreen
        CapabilityStatus.PENDING_APPROVAL -> colors.warningAmber
        CapabilityStatus.DISABLED -> colors.textSecondary
        CapabilityStatus.INCOMPATIBLE,
        CapabilityStatus.QUARANTINED_CORRUPTED -> colors.errorRed
    }

    val integrityText = when {
        isBuiltIn -> "Built-in"
        cap.status == CapabilityStatus.QUARANTINED_CORRUPTED -> "CORRUPTED (Quarantined)"
        else -> "SHA-256 Verified"
    }

    val compatText = if (cap.isCompatibleWithDeviceSdk) {
        "SDK ${cap.minAndroidSdk}+"
    } else {
        "Requires SDK ${cap.minAndroidSdk}"
    }

    DarkGlassCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = statusColor
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = cap.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary
                    )
                    Text(
                        text = "${cap.id} • v${cap.version} • ${cap.packageType.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }
                Text(
                    text = cap.status.name,
                    style = MorvaxTelemetryLabelStyle,
                    color = statusColor
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = cap.description,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "$compatText • $integrityText",
                style = MaterialTheme.typography.labelSmall,
                color = colors.textSecondary
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (cap.status == CapabilityStatus.ACTIVE) {
                    Button(
                        onClick = onRun,
                        enabled = !isWorkflowRunning && cap.isCompatibleWithDeviceSdk,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.neonGreen,
                            contentColor = colors.deepBackground
                        )
                    ) { Text("Run") }
                }

                if (!isBuiltIn) {
                    if (cap.status == CapabilityStatus.PENDING_APPROVAL || cap.status == CapabilityStatus.DISABLED) {
                        Button(
                            onClick = onActivate,
                            enabled = cap.isCompatibleWithDeviceSdk,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.dimGreen,
                                contentColor = colors.neonGreen
                            )
                        ) { Text("Activate") }
                    } else if (cap.status == CapabilityStatus.ACTIVE) {
                        OutlinedButton(
                            onClick = onDisable,
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, colors.warningAmber)
                        ) { Text("Disable", color = colors.warningAmber) }
                    }

                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, colors.errorRed, RoundedCornerShape(10.dp))
                            .clickable(onClick = onRequestRemove)
                            .semantics { contentDescription = "Remove ${cap.name}" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxDeleteIcon(tint = colors.errorRed)
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkflowInputDialog(
    capability: CapabilitySummary,
    onDismiss: () -> Unit,
    onSubmit: (Map<String, String>) -> Unit
) {
    val colors = LocalMorvaxColors.current
    val specs = remember(capability.id) { extractInputSpecs(capability) }
    val values = remember(capability.id) {
        mutableStateMapOf<String, String>().apply {
            specs.forEach { spec ->
                val def = spec.defaultValue
                if (def != null) {
                    val str = when (def) {
                        is ManifestScalarValue.Str -> def.value
                        is ManifestScalarValue.IntVal -> def.value.toString()
                        is ManifestScalarValue.BoolVal -> def.value.toString()
                    }
                    put(spec.name, str)
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceDark,
        title = { Text("Inputs: ${capability.name}", color = colors.neonGreen) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                specs.forEach { spec ->
                    OutlinedTextField(
                        value = values[spec.name] ?: "",
                        onValueChange = { values[spec.name] = it },
                        singleLine = true,
                        label = {
                            val reqTag = if (spec.required) " (Required)" else " (Optional)"
                            Text("${spec.name} [${spec.type.name}]$reqTag", color = colors.textSecondary)
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.neonGreen,
                            unfocusedBorderColor = colors.borderDim,
                            focusedTextColor = colors.textPrimary,
                            unfocusedTextColor = colors.textPrimary
                        )
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(values.toMap()) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.neonGreen,
                    contentColor = colors.deepBackground
                )
            ) { Text("Continue") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = colors.textSecondary) }
        }
    )
}

@Composable
private fun WorkflowRunConsentDialog(
    confirmUi: PendingWorkflowRunConfirmationUi,
    onConfirm: (ApprovalScope, Boolean) -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    var selectedScope by remember(confirmUi.runId) { mutableStateOf(ApprovalScope.SESSION) }
    var cloudConsented by remember(confirmUi.runId) { mutableStateOf(false) }

    val hasMissingOs = confirmUi.missingOsPermissions.isNotEmpty()
    val cloudNeedsConsent = confirmUi.cloudDisclosure != null
    val canStart = !hasMissingOs && (!cloudNeedsConsent || cloudConsented)

    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = colors.surfaceDark,
        title = { Text("Confirm Execution", color = colors.neonGreen) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "${confirmUi.capabilityName} (v${confirmUi.packageVersion})",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.textPrimary
                )
                Text(
                    text = "Steps: ${confirmUi.totalSteps} • Timeout: ${confirmUi.totalTimeoutMs / 1000}s",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textSecondary
                )

                if (confirmUi.lifecycleUncertainWarning) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Previous session approval expired after leaving foreground. Re-approval required.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.warningAmber
                    )
                }

                if (hasMissingOs) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Missing Android permissions (grant in system settings):",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.errorRed
                    )
                    confirmUi.missingOsPermissions.forEach { perm ->
                        Text(
                            text = "• ${perm.osPermission ?: perm.permissionId}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.errorRed
                        )
                    }
                }

                if (confirmUi.pendingApprovals.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "PERMISSIONS REQUESTED",
                        style = MorvaxTelemetryLabelStyle,
                        color = colors.neonGreen
                    )
                    confirmUi.pendingApprovals.forEach { req ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "• ${req.permissionId} [${req.sensitivity.name}]: ${req.reason}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val isSession = selectedScope == ApprovalScope.SESSION
                        OutlinedButton(
                            onClick = { selectedScope = ApprovalScope.SESSION },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, if (isSession) colors.neonGreen else colors.borderDim)
                        ) {
                            Text(
                                text = "Session (15m)",
                                color = if (isSession) colors.neonGreen else colors.textSecondary
                            )
                        }
                        OutlinedButton(
                            onClick = { selectedScope = ApprovalScope.PERSISTENT },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, if (!isSession) colors.neonGreen else colors.borderDim)
                        ) {
                            Text(
                                text = "Always (v${confirmUi.packageVersion})",
                                color = if (!isSession) colors.neonGreen else colors.textSecondary
                            )
                        }
                    }
                }

                confirmUi.cloudDisclosure?.let { cloud ->
                    Spacer(modifier = Modifier.height(10.dp))
                    DarkGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        borderColor = colors.warningAmber
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "CLOUD AI TRANSFER NOTICE",
                                style = MorvaxTelemetryLabelStyle,
                                color = colors.warningAmber
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Provider: ${cloud.providerDisplayName} (${cloud.modelId})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textPrimary
                            )
                            Text(
                                text = "Capability: ${cloud.capabilityId} v${cloud.capabilityVersion} (${cloud.capabilitySha256.take(12)}...)",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary
                            )
                            Text(
                                text = "AI Steps: ${cloud.stepIdsUsingCloud.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary
                            )
                            Text(
                                text = "Fields: ${if (cloud.dataFieldsIncluded.isEmpty()) "None" else cloud.dataFieldsIncluded.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = cloud.transferPurpose,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textSecondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { cloudConsented = !cloudConsented },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = cloudConsented,
                                    onCheckedChange = { cloudConsented = it },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = colors.neonGreen,
                                        checkmarkColor = colors.deepBackground,
                                        uncheckedColor = colors.textSecondary
                                    )
                                )
                                Text(
                                    text = "I acknowledge Cloud AI usage (exact payload review will appear before dispatch).",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textPrimary
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selectedScope, cloudConsented) },
                enabled = canStart,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.neonGreen,
                    contentColor = colors.deepBackground
                )
            ) { Text("Run") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = colors.textSecondary)
            }
        }
    )
}

private fun extractInputSpecs(cap: CapabilitySummary): List<ParameterSpec> {
    return when (val m = cap.manifest) {
        is SkillManifest -> m.inputSchema
        is WorkflowManifest -> m.inputs
        null -> emptyList()
    }
}
