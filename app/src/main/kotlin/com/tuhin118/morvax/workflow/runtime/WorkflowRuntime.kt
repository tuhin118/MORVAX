package com.tuhin118.morvax.workflow.runtime

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.ai.manager.AiProviderManager
import com.tuhin118.morvax.capability.audit.CapabilityAuditLogger
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CloudConsentGrant
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.PendingCloudConsentRequest
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.model.WorkflowRunRecord
import com.tuhin118.morvax.capability.model.WorkflowRunState
import com.tuhin118.morvax.capability.permission.CapabilityPermissionEvaluator
import com.tuhin118.morvax.capability.permission.PermissionEvaluationResult
import com.tuhin118.morvax.capability.registry.CapabilityExecutionLease
import com.tuhin118.morvax.capability.registry.CapabilityRegistry
import com.tuhin118.morvax.capability.registry.CapabilityVerifyOutcome
import com.tuhin118.morvax.capability.registry.ExecutionLeaseResult
import com.tuhin118.morvax.capability.repository.CapabilityRepository
import com.tuhin118.morvax.capability.security.ImmutableSecurityKernel
import com.tuhin118.morvax.capability.tools.AiReasonTool
import com.tuhin118.morvax.capability.tools.BuiltInToolRegistry
import com.tuhin118.morvax.capability.tools.BuiltInToolResult
import com.tuhin118.morvax.capability.tools.ToolExecutionContext
import com.tuhin118.morvax.capability.validation.JsonCanonicalizer
import com.tuhin118.morvax.workflow.planner.PlannedStep
import com.tuhin118.morvax.workflow.planner.WorkflowExecutionPlan
import com.tuhin118.morvax.workflow.verifier.ExecutionVerifier
import com.tuhin118.morvax.workflow.verifier.VerificationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class WorkflowRunUiSnapshot(
    val runId: String? = null,
    val capabilityId: String? = null,
    val capabilityName: String? = null,
    val state: WorkflowRunState = WorkflowRunState.CREATED,
    val currentStepIndex: Int = 0,
    val totalSteps: Int = 0,
    val currentStepId: String? = null,
    val pendingCloudConsent: PendingCloudConsentRequest? = null,
    val outputSummary: String? = null,
    val failureCode: WorkflowFailureCode? = null,
    val failureMessage: String? = null
) {
    val isActive: Boolean
        get() = state == WorkflowRunState.CREATED ||
            state == WorkflowRunState.VALIDATING ||
            state == WorkflowRunState.AWAITING_APPROVAL ||
            state == WorkflowRunState.RUNNING ||
            state == WorkflowRunState.VERIFYING
}

class WorkflowRuntime(
    private val repository: CapabilityRepository,
    private val capabilityRegistry: CapabilityRegistry,
    private val toolRegistry: BuiltInToolRegistry,
    private val permissionEvaluator: CapabilityPermissionEvaluator,
    private val executionVerifier: ExecutionVerifier,
    private val auditLogger: CapabilityAuditLogger,
    private val aiProviderManager: AiProviderManager
) {

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val singleActiveWorkflowGate = AtomicBoolean(false)
    private val activeRunningCapabilityId = AtomicReference<String?>(null)
    private val activeRunJob = AtomicReference<Job?>(null)

    private val pendingCloudDecisionMutex = Mutex()
    private var pendingCloudDecision: PendingCloudConsentSlot? = null

    private val _activeSnapshot = MutableStateFlow(WorkflowRunUiSnapshot())
    val activeSnapshot: StateFlow<WorkflowRunUiSnapshot> = _activeSnapshot.asStateFlow()

    fun isCapabilityActivelyRunning(capabilityId: String): Boolean {
        return activeRunningCapabilityId.get() == capabilityId
    }

    suspend fun submitCloudConsentGrant(grant: CloudConsentGrant): Boolean {
        return pendingCloudDecisionMutex.withLock {
            val slot = pendingCloudDecision ?: return@withLock false
            if (slot.runId != grant.runId || slot.stepId != grant.stepId) {
                return@withLock false
            }
            slot.deferred.complete(CloudConsentDecision.Approved(grant))
        }
    }

    suspend fun declinePendingCloudConsent(runId: String, stepId: String): Boolean {
        return pendingCloudDecisionMutex.withLock {
            val slot = pendingCloudDecision ?: return@withLock false
            if (slot.runId != runId || slot.stepId != stepId) {
                return@withLock false
            }
            slot.deferred.complete(CloudConsentDecision.Declined)
        }
    }

    suspend fun executeApprovedPlan(
        plan: WorkflowExecutionPlan,
        userConfirmedExecution: Boolean,
        cloudTransferConsented: Boolean,
        memoryCloudConsentGranted: Boolean = false
    ): Boolean {
        if (!singleActiveWorkflowGate.compareAndSet(false, true)) {
            return false
        }

        var launched = false
        var acquiredLease: CapabilityExecutionLease? = null
        val leaseReleased = AtomicBoolean(false)

        try {
            if (!userConfirmedExecution) {
                _activeSnapshot.value = WorkflowRunUiSnapshot(
                    runId = plan.runId,
                    capabilityId = plan.capability.id,
                    capabilityName = plan.capability.name,
                    state = WorkflowRunState.CANCELLED,
                    totalSteps = plan.orderedSteps.size,
                    failureCode = WorkflowFailureCode.USER_DECLINED,
                    failureMessage = "Explicit user confirmation is required to execute this workflow."
                )
                return false
            }

            if (plan.cloudDisclosure != null && !cloudTransferConsented) {
                _activeSnapshot.value = WorkflowRunUiSnapshot(
                    runId = plan.runId,
                    capabilityId = plan.capability.id,
                    capabilityName = plan.capability.name,
                    state = WorkflowRunState.CANCELLED,
                    totalSteps = plan.orderedSteps.size,
                    failureCode = WorkflowFailureCode.CLOUD_CONSENT_REQUIRED,
                    failureMessage = "Cloud AI data-transfer consent is required."
                )
                return false
            }

            // Atomically verify ACTIVE status, compatibility, version, and SHA-256 digest while
            // acquiring the exclusive execution lease in CapabilityRegistry.
            when (
                val leaseResult = capabilityRegistry.tryAcquireExecutionLease(
                    runId = plan.runId,
                    capabilityId = plan.capability.id,
                    expectedVersion = plan.capability.version,
                    expectedSha256 = plan.capability.sha256Digest
                )
            ) {
                is ExecutionLeaseResult.Rejected -> {
                    _activeSnapshot.value = WorkflowRunUiSnapshot(
                        runId = plan.runId,
                        capabilityId = plan.capability.id,
                        capabilityName = plan.capability.name,
                        state = WorkflowRunState.FAILED,
                        totalSteps = plan.orderedSteps.size,
                        failureCode = leaseResult.code,
                        failureMessage = leaseResult.message
                    )
                    return false
                }
                is ExecutionLeaseResult.Acquired -> {
                    acquiredLease = leaseResult.lease
                    activeRunningCapabilityId.set(plan.capability.id)
                }
            }

            val disclosure = plan.cloudDisclosure
            if (disclosure != null) {
                val currentConfig = aiProviderManager.config.value
                if (currentConfig.providerIdKey != disclosure.providerIdKey ||
                    currentConfig.modelId != disclosure.modelId
                ) {
                    _activeSnapshot.value = WorkflowRunUiSnapshot(
                        runId = plan.runId,
                        capabilityId = plan.capability.id,
                        capabilityName = plan.capability.name,
                        state = WorkflowRunState.FAILED,
                        totalSteps = plan.orderedSteps.size,
                        failureCode = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                        failureMessage = "Active AI provider or model changed after workflow plan was prepared; please confirm again."
                    )
                    return false
                }
            }

            // Verify live OS permissions & MORVAX approvals before admitting execution.
            when (permissionEvaluator.evaluateForExecution(plan.capability)) {
                PermissionEvaluationResult.Granted -> Unit
                is PermissionEvaluationResult.MissingOsPermissions -> {
                    _activeSnapshot.value = WorkflowRunUiSnapshot(
                        runId = plan.runId,
                        capabilityId = plan.capability.id,
                        capabilityName = plan.capability.name,
                        state = WorkflowRunState.FAILED,
                        totalSteps = plan.orderedSteps.size,
                        failureCode = WorkflowFailureCode.PERMISSION_REQUIRED,
                        failureMessage = "Required Android OS permission is not granted."
                    )
                    return false
                }
                is PermissionEvaluationResult.NeedsUserApproval -> {
                    _activeSnapshot.value = WorkflowRunUiSnapshot(
                        runId = plan.runId,
                        capabilityId = plan.capability.id,
                        capabilityName = plan.capability.name,
                        state = WorkflowRunState.FAILED,
                        totalSteps = plan.orderedSteps.size,
                        failureCode = WorkflowFailureCode.PERMISSION_REQUIRED,
                        failureMessage = "Required capability permission approval is missing or expired."
                    )
                    return false
                }
                PermissionEvaluationResult.LifecycleUncertainFailClosed -> {
                    _activeSnapshot.value = WorkflowRunUiSnapshot(
                        runId = plan.runId,
                        capabilityId = plan.capability.id,
                        capabilityName = plan.capability.name,
                        state = WorkflowRunState.FAILED,
                        totalSteps = plan.orderedSteps.size,
                        failureCode = WorkflowFailureCode.PERMISSION_REVOKED,
                        failureMessage = "Session permission invalidated because foreground state could not be confirmed."
                    )
                    return false
                }
            }

            val lease = acquiredLease!!
            // Create LAZY job so activeRunJob assignment and invokeOnCompletion registration
            // complete atomically BEFORE execution or completion can occur.
            val job = runtimeScope.launch(start = CoroutineStart.LAZY) {
                val selfJob = coroutineContext[Job]
                try {
                    runWorkflowInternal(
                        plan = plan,
                        lease = lease,
                        cloudTransferConsented = cloudTransferConsented,
                        memoryCloudConsentGranted = memoryCloudConsentGranted
                    )
                } finally {
                    withContext(NonCancellable) {
                        if (selfJob != null) {
                            activeRunJob.compareAndSet(selfJob, null)
                        }
                        if (leaseReleased.compareAndSet(false, true)) {
                            capabilityRegistry.releaseExecutionLease(lease)
                        }
                        activeRunningCapabilityId.set(null)
                        singleActiveWorkflowGate.set(false)
                    }
                }
            }

            launched = true
            activeRunJob.set(job)
            job.invokeOnCompletion {
                // Ownership-safe cleanup: clears activeRunJob ONLY if it still points to this Job.
                activeRunJob.compareAndSet(job, null)
                if (leaseReleased.compareAndSet(false, true)) {
                    // Fallback when Job is cancelled before entering coroutine body.
                    activeRunningCapabilityId.set(null)
                    runtimeScope.launch(NonCancellable) {
                        capabilityRegistry.releaseExecutionLease(lease)
                        singleActiveWorkflowGate.set(false)
                    }
                }
            }
            job.start()
            return true
        } finally {
            if (!launched) {
                withContext(NonCancellable) {
                    val leaseToRelease = acquiredLease
                    if (leaseToRelease != null && leaseReleased.compareAndSet(false, true)) {
                        capabilityRegistry.releaseExecutionLease(leaseToRelease)
                    }
                    activeRunningCapabilityId.set(null)
                    singleActiveWorkflowGate.set(false)
                }
            }
        }
    }

    fun cancelActiveRun() {
        activeRunJob.get()?.cancel()
    }

    private suspend fun runWorkflowInternal(
        plan: WorkflowExecutionPlan,
        lease: CapabilityExecutionLease,
        cloudTransferConsented: Boolean,
        memoryCloudConsentGranted: Boolean
    ) {
        val startedAt = System.currentTimeMillis()
        val totalSteps = plan.orderedSteps.size

        _activeSnapshot.value = WorkflowRunUiSnapshot(
            runId = plan.runId,
            capabilityId = plan.capability.id,
            capabilityName = plan.capability.name,
            state = WorkflowRunState.CREATED,
            currentStepIndex = 0,
            totalSteps = totalSteps
        )
        persistState(plan, WorkflowRunState.CREATED, 0, null, startedAt)

        try {
            _activeSnapshot.update { it.copy(state = WorkflowRunState.VALIDATING, pendingCloudConsent = null) }
            persistState(plan, WorkflowRunState.VALIDATING, 0, null, startedAt)

            // Re-verify execution lease, ACTIVE status, version, and SHA-256 right before starting.
            when (val verifyPre = capabilityRegistry.verifyExecutionLease(lease)) {
                is CapabilityVerifyOutcome.Rejected -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = verifyPre.code,
                        message = verifyPre.message,
                        startedAt = startedAt
                    )
                    return
                }
                is CapabilityVerifyOutcome.ActiveAndMatching -> Unit
            }

            // Pre-flight permission evaluation before entering RUNNING.
            when (permissionEvaluator.evaluateForExecution(plan.capability)) {
                PermissionEvaluationResult.Granted -> Unit
                is PermissionEvaluationResult.MissingOsPermissions -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = WorkflowFailureCode.PERMISSION_REQUIRED,
                        message = "Required Android OS permission is not granted.",
                        startedAt = startedAt
                    )
                    return
                }
                is PermissionEvaluationResult.NeedsUserApproval -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = WorkflowFailureCode.PERMISSION_REQUIRED,
                        message = "Required capability permission approval is missing or expired.",
                        startedAt = startedAt
                    )
                    return
                }
                PermissionEvaluationResult.LifecycleUncertainFailClosed -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = WorkflowFailureCode.PERMISSION_REVOKED,
                        message = "Session permission invalidated because foreground state could not be confirmed.",
                        startedAt = startedAt
                    )
                    return
                }
            }

            auditLogger.logWorkflowStarted(
                runId = plan.runId,
                capabilityId = plan.capability.id,
                version = plan.capability.version,
                stepCount = totalSteps
            )

            _activeSnapshot.update { it.copy(state = WorkflowRunState.RUNNING, pendingCloudConsent = null) }
            persistState(plan, WorkflowRunState.RUNNING, 0, null, startedAt)

            val stepOutputs = linkedMapOf<String, Map<String, ManifestScalarValue>>()
            var lastOutputs: Map<String, ManifestScalarValue> = emptyMap()
            var remainingExecutionBudgetMs = plan.totalTimeoutMs

            for ((index, step) in plan.orderedSteps.withIndex()) {
                currentCoroutineContext().ensureActive()
                val stepNumber = index + 1

                _activeSnapshot.update {
                    it.copy(
                        state = WorkflowRunState.RUNNING,
                        currentStepIndex = stepNumber,
                        currentStepId = step.stepId,
                        pendingCloudConsent = null
                    )
                }
                persistState(plan, WorkflowRunState.RUNNING, stepNumber, null, startedAt)

                // Re-verify execution lease, capability state, version, digest, and permissions before EVERY step.
                when (val stepVerify = capabilityRegistry.verifyExecutionLease(lease)) {
                    is CapabilityVerifyOutcome.Rejected -> {
                        throw WorkflowAbortException(
                            state = WorkflowRunState.FAILED,
                            code = stepVerify.code,
                            stepIndex = stepNumber,
                            message = stepVerify.message
                        )
                    }
                    is CapabilityVerifyOutcome.ActiveAndMatching -> Unit
                }

                if (permissionEvaluator.evaluateForExecution(plan.capability) !is PermissionEvaluationResult.Granted) {
                    throw WorkflowAbortException(
                        state = WorkflowRunState.FAILED,
                        code = WorkflowFailureCode.PERMISSION_REVOKED,
                        stepIndex = stepNumber,
                        message = "Permission was revoked before step '${step.stepId}'."
                    )
                }

                val resolvedArgs = resolveStepArguments(step, plan.resolvedInputs, stepOutputs)
                    ?: throw WorkflowAbortException(
                        state = WorkflowRunState.FAILED,
                        code = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                        stepIndex = stepNumber,
                        message = "Failed to bind template arguments for step '${step.stepId}'."
                    )

                val tool = toolRegistry.getTool(step.toolId)
                    ?: throw WorkflowAbortException(
                        state = WorkflowRunState.FAILED,
                        code = WorkflowFailureCode.TOOL_UNAVAILABLE,
                        stepIndex = stepNumber,
                        message = "Built-in tool '${step.toolId}' is unavailable."
                    )

                val stepGrant: CloudConsentGrant? = if (tool.requiresCloudAi) {
                    requestAndVerifyPreDispatchCloudConsent(
                        plan = plan,
                        lease = lease,
                        step = step,
                        stepNumber = stepNumber,
                        resolvedArgs = resolvedArgs,
                        cloudTransferConsented = cloudTransferConsented,
                        startedAt = startedAt
                    )
                } else {
                    null
                }

                if (remainingExecutionBudgetMs <= 0L) {
                    throw WorkflowAbortException(
                        state = WorkflowRunState.TIMED_OUT,
                        code = WorkflowFailureCode.WORKFLOW_TIMED_OUT,
                        stepIndex = stepNumber,
                        message = "Workflow exceeded total execution timeout (${plan.totalTimeoutMs} ms)."
                    )
                }

                val execContext = ToolExecutionContext(
                    runId = plan.runId,
                    stepId = step.stepId,
                    capabilityId = plan.capability.id,
                    capabilityVersion = plan.capability.version,
                    capabilitySha256 = plan.capability.sha256Digest,
                    cloudTransferConsented = cloudTransferConsented,
                    memoryCloudConsentGranted = memoryCloudConsentGranted,
                    cloudConsentGrant = stepGrant
                )

                val effectiveTimeoutMs = minOf(step.timeoutMs.toLong(), remainingExecutionBudgetMs)
                val isTotalBudgetBound = remainingExecutionBudgetMs < step.timeoutMs.toLong()
                val stepStartMs = System.currentTimeMillis()

                val toolResult = try {
                    withTimeout(effectiveTimeoutMs) {
                        toolRegistry.executeToolSafely(step.toolId, resolvedArgs, execContext)
                    }
                } catch (timeoutEx: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw WorkflowAbortException(
                        state = WorkflowRunState.TIMED_OUT,
                        code = if (isTotalBudgetBound) {
                            WorkflowFailureCode.WORKFLOW_TIMED_OUT
                        } else {
                            WorkflowFailureCode.STEP_TIMED_OUT
                        },
                        stepIndex = stepNumber,
                        message = if (isTotalBudgetBound) {
                            "Workflow exceeded total timeout (${plan.totalTimeoutMs} ms) during step '${step.stepId}'."
                        } else {
                            "Step '${step.stepId}' timed out after ${step.timeoutMs} ms."
                        },
                        cause = timeoutEx
                    )
                } finally {
                    val elapsed = (System.currentTimeMillis() - stepStartMs).coerceAtLeast(0L)
                    remainingExecutionBudgetMs = (remainingExecutionBudgetMs - elapsed).coerceAtLeast(0L)
                }

                when (toolResult) {
                    is BuiltInToolResult.Failure -> {
                        val targetState = when (toolResult.failureCode) {
                            WorkflowFailureCode.VERIFICATION_FAILED -> WorkflowRunState.VERIFICATION_FAILED
                            WorkflowFailureCode.CANCELLED_BY_USER,
                            WorkflowFailureCode.USER_DECLINED -> WorkflowRunState.CANCELLED
                            else -> WorkflowRunState.FAILED
                        }
                        throw WorkflowAbortException(
                            state = targetState,
                            code = toolResult.failureCode,
                            stepIndex = stepNumber,
                            message = toolResult.userMessage
                        )
                    }
                    is BuiltInToolResult.Success -> {
                        when (val vOutcome = executionVerifier.verifyStepOutput(step.verify, toolResult.outputs)) {
                            is VerificationOutcome.Failed -> {
                                throw WorkflowAbortException(
                                    state = WorkflowRunState.VERIFICATION_FAILED,
                                    code = WorkflowFailureCode.VERIFICATION_FAILED,
                                    stepIndex = stepNumber,
                                    message = "Step '${step.stepId}' failed verification: ${vOutcome.reason}"
                                )
                            }
                            VerificationOutcome.Verified -> {
                                stepOutputs[step.stepId] = toolResult.outputs
                                lastOutputs = toolResult.outputs
                            }
                        }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            _activeSnapshot.update { it.copy(state = WorkflowRunState.VERIFYING, pendingCloudConsent = null) }
            persistState(plan, WorkflowRunState.VERIFYING, totalSteps, null, startedAt)

            val finalText = executionVerifier.extractFinalSummaryText(lastOutputs)
            if (finalText.isNullOrBlank()) {
                failRun(
                    plan = plan,
                    state = WorkflowRunState.VERIFICATION_FAILED,
                    stepIndex = totalSteps,
                    failureCode = WorkflowFailureCode.VERIFICATION_FAILED,
                    message = "Workflow produced no verifiable output.",
                    startedAt = startedAt
                )
                return
            }

            val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            persistState(plan, WorkflowRunState.COMPLETED, totalSteps, null, startedAt)
            auditLogger.logWorkflowCompleted(plan.runId, plan.capability.id, totalSteps, durationMs)
            capabilityRegistry.refreshRunHistory()

            _activeSnapshot.update {
                it.copy(
                    state = WorkflowRunState.COMPLETED,
                    pendingCloudConsent = null,
                    outputSummary = finalText,
                    failureCode = null,
                    failureMessage = null
                )
            }
        } catch (abort: WorkflowAbortException) {
            failRun(
                plan = plan,
                state = abort.state,
                stepIndex = abort.stepIndex,
                failureCode = abort.code,
                message = abort.message,
                startedAt = startedAt
            )
        } catch (_: TimeoutCancellationException) {
            failRun(
                plan = plan,
                state = WorkflowRunState.TIMED_OUT,
                stepIndex = _activeSnapshot.value.currentStepIndex,
                failureCode = WorkflowFailureCode.WORKFLOW_TIMED_OUT,
                message = "Workflow exceeded total timeout (${plan.totalTimeoutMs} ms).",
                startedAt = startedAt
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                clearPendingCloudDecisionSlot()
                failRun(
                    plan = plan,
                    state = WorkflowRunState.CANCELLED,
                    stepIndex = _activeSnapshot.value.currentStepIndex,
                    failureCode = WorkflowFailureCode.CANCELLED_BY_USER,
                    message = "Workflow cancelled.",
                    startedAt = startedAt
                )
            }
            throw ce
        } catch (_: Exception) {
            failRun(
                plan = plan,
                state = WorkflowRunState.FAILED,
                stepIndex = _activeSnapshot.value.currentStepIndex,
                failureCode = WorkflowFailureCode.TOOL_EXECUTION_FAILED,
                message = "Workflow execution failed due to an unexpected internal error.",
                startedAt = startedAt
            )
        } finally {
            withContext(NonCancellable) {
                clearPendingCloudDecisionSlot()
            }
        }
    }

    private suspend fun requestAndVerifyPreDispatchCloudConsent(
        plan: WorkflowExecutionPlan,
        lease: CapabilityExecutionLease,
        step: PlannedStep,
        stepNumber: Int,
        resolvedArgs: Map<String, ManifestScalarValue>,
        cloudTransferConsented: Boolean,
        startedAt: Long
    ): CloudConsentGrant {
        val disclosure = plan.cloudDisclosure
        if (!cloudTransferConsented || disclosure == null) {
            throw WorkflowAbortException(
                state = WorkflowRunState.CANCELLED,
                code = WorkflowFailureCode.CLOUD_CONSENT_REQUIRED,
                stepIndex = stepNumber,
                message = "Explicit Cloud AI consent is required before step '${step.stepId}'."
            )
        }

        val currentConfigPre = aiProviderManager.config.value
        if (currentConfigPre.providerIdKey != disclosure.providerIdKey ||
            currentConfigPre.modelId != disclosure.modelId
        ) {
            throw WorkflowAbortException(
                state = WorkflowRunState.FAILED,
                code = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                stepIndex = stepNumber,
                message = "Active AI provider or model changed since workflow plan was created; re-confirm and run again."
            )
        }

        val taskPrompt = (resolvedArgs["taskPrompt"] as? ManifestScalarValue.Str)?.value?.trim().orEmpty()
        if (taskPrompt.isEmpty() || taskPrompt.length > CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS) {
            throw WorkflowAbortException(
                state = WorkflowRunState.FAILED,
                code = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                stepIndex = stepNumber,
                message = "Cloud AI taskPrompt is empty or exceeds maximum length."
            )
        }
        val untrustedInstruction =
            (resolvedArgs["untrustedInstruction"] as? ManifestScalarValue.Str)?.value?.trim().orEmpty()
        if (untrustedInstruction.length > CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS) {
            throw WorkflowAbortException(
                state = WorkflowRunState.FAILED,
                code = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                stepIndex = stepNumber,
                message = "Cloud AI instruction exceeds maximum length."
            )
        }

        val exactUserPayload = AiReasonTool.buildUserEnvelope(
            capabilityId = plan.capability.id,
            taskPrompt = taskPrompt,
            untrustedInstruction = untrustedInstruction
        )
        val payloadBytes = exactUserPayload.toByteArray(Charsets.UTF_8).size
        val payloadSha256 = JsonCanonicalizer.computeSha256Hex(exactUserPayload)

        val providerDisplayName = aiProviderManager.getActiveProviderDescriptor()?.displayName
            ?: currentConfigPre.activeProviderId.displayName

        val consentRequest = PendingCloudConsentRequest(
            runId = plan.runId,
            stepId = step.stepId,
            capabilityId = plan.capability.id,
            capabilityName = plan.capability.name,
            capabilityVersion = plan.capability.version,
            capabilitySha256 = plan.capability.sha256Digest,
            providerIdKey = currentConfigPre.providerIdKey,
            providerDisplayName = providerDisplayName,
            modelId = currentConfigPre.modelId,
            dataFieldsIncluded = disclosure.dataFieldsIncluded,
            exactSystemInstructionSummary = ImmutableSecurityKernel.TRUSTED_WORKFLOW_SYSTEM_INSTRUCTION,
            exactFullUserPayload = exactUserPayload,
            payloadSha256 = payloadSha256,
            payloadBytes = payloadBytes,
            transferPurpose = disclosure.transferPurpose,
            includesPersonalMemory = disclosure.includesPersonalMemory,
            isSingleRunConsentOnly = true
        )

        val deferred = CompletableDeferred<CloudConsentDecision>()
        pendingCloudDecisionMutex.withLock {
            pendingCloudDecision = PendingCloudConsentSlot(
                runId = plan.runId,
                stepId = step.stepId,
                deferred = deferred
            )
        }

        _activeSnapshot.update {
            it.copy(
                state = WorkflowRunState.AWAITING_APPROVAL,
                currentStepIndex = stepNumber,
                currentStepId = step.stepId,
                pendingCloudConsent = consentRequest
            )
        }
        persistState(plan, WorkflowRunState.AWAITING_APPROVAL, stepNumber, null, startedAt)

        val decision = try {
            deferred.await()
        } finally {
            withContext(NonCancellable) {
                clearPendingCloudDecisionSlot()
                _activeSnapshot.update { it.copy(pendingCloudConsent = null) }
            }
        }

        when (decision) {
            CloudConsentDecision.Declined -> {
                throw WorkflowAbortException(
                    state = WorkflowRunState.CANCELLED,
                    code = WorkflowFailureCode.USER_DECLINED,
                    stepIndex = stepNumber,
                    message = "Cloud AI data transfer was declined by the user."
                )
            }
            is CloudConsentDecision.Approved -> {
                val grant = decision.grant
                if (grant.runId != plan.runId ||
                    grant.stepId != step.stepId ||
                    grant.capabilityId != plan.capability.id ||
                    grant.capabilityVersion != plan.capability.version ||
                    grant.capabilitySha256 != plan.capability.sha256Digest ||
                    !JsonCanonicalizer.digestsMatchConstantTime(grant.payloadSha256, payloadSha256)
                ) {
                    throw WorkflowAbortException(
                        state = WorkflowRunState.FAILED,
                        code = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                        stepIndex = stepNumber,
                        message = "Cloud consent grant did not match the current step payload."
                    )
                }

                // Re-verify execution lease, capability state, permissions, and active provider/model.
                when (val postConsentVerify = capabilityRegistry.verifyExecutionLease(lease)) {
                    is CapabilityVerifyOutcome.Rejected -> {
                        throw WorkflowAbortException(
                            state = WorkflowRunState.FAILED,
                            code = postConsentVerify.code,
                            stepIndex = stepNumber,
                            message = postConsentVerify.message
                        )
                    }
                    is CapabilityVerifyOutcome.ActiveAndMatching -> Unit
                }

                if (permissionEvaluator.evaluateForExecution(plan.capability) !is PermissionEvaluationResult.Granted) {
                    throw WorkflowAbortException(
                        state = WorkflowRunState.FAILED,
                        code = WorkflowFailureCode.PERMISSION_REVOKED,
                        stepIndex = stepNumber,
                        message = "Capability permission expired or was revoked during Cloud consent."
                    )
                }

                val currentConfigPost = aiProviderManager.config.value
                if (currentConfigPost.providerIdKey != grant.providerIdKey ||
                    currentConfigPost.modelId != grant.modelId
                ) {
                    throw WorkflowAbortException(
                        state = WorkflowRunState.FAILED,
                        code = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                        stepIndex = stepNumber,
                        message = "AI provider or model changed during Cloud consent; dispatch aborted."
                    )
                }

                _activeSnapshot.update {
                    it.copy(
                        state = WorkflowRunState.RUNNING,
                        pendingCloudConsent = null
                    )
                }
                persistState(plan, WorkflowRunState.RUNNING, stepNumber, null, startedAt)
                return grant
            }
        }
    }

    private suspend fun clearPendingCloudDecisionSlot() {
        pendingCloudDecisionMutex.withLock {
            pendingCloudDecision = null
        }
    }

    private fun resolveStepArguments(
        step: PlannedStep,
        inputs: Map<String, ManifestScalarValue>,
        stepOutputs: Map<String, Map<String, ManifestScalarValue>>
    ): Map<String, ManifestScalarValue>? {
        val resolved = linkedMapOf<String, ManifestScalarValue>()
        for ((key, value) in step.arguments) {
            resolved[key] = when (value) {
                is ManifestScalarValue.Str -> {
                    val bound = ImmutableSecurityKernel.resolveTemplateSinglePass(
                        template = value.value,
                        inputs = inputs,
                        stepOutputs = stepOutputs
                    ) ?: return null
                    ManifestScalarValue.Str(bound)
                }
                is ManifestScalarValue.IntVal,
                is ManifestScalarValue.BoolVal -> value
            }
        }
        return resolved
    }

    private suspend fun failRun(
        plan: WorkflowExecutionPlan,
        state: WorkflowRunState,
        stepIndex: Int,
        failureCode: WorkflowFailureCode,
        message: String,
        startedAt: Long
    ) {
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        persistState(plan, state, stepIndex, failureCode, startedAt)
        auditLogger.logWorkflowFailed(plan.runId, plan.capability.id, state, failureCode, durationMs)
        capabilityRegistry.refreshRunHistory()
        _activeSnapshot.update {
            it.copy(
                state = state,
                currentStepIndex = stepIndex,
                pendingCloudConsent = null,
                failureCode = failureCode,
                failureMessage = message
            )
        }
    }

    private suspend fun persistState(
        plan: WorkflowExecutionPlan,
        state: WorkflowRunState,
        stepIndex: Int,
        failureCode: WorkflowFailureCode?,
        startedAt: Long
    ) {
        repository.recordWorkflowRun(
            WorkflowRunRecord(
                runId = plan.runId,
                capabilityId = plan.capability.id,
                packageVersion = plan.capability.version,
                state = state,
                currentStepIndex = stepIndex,
                totalSteps = plan.orderedSteps.size,
                failureCode = failureCode,
                startedAtMs = startedAt,
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }

    private sealed interface CloudConsentDecision {
        data class Approved(val grant: CloudConsentGrant) : CloudConsentDecision
        data object Declined : CloudConsentDecision
    }

    private data class PendingCloudConsentSlot(
        val runId: String,
        val stepId: String,
        val deferred: CompletableDeferred<CloudConsentDecision>
    )

    private class WorkflowAbortException(
        val state: WorkflowRunState,
        val code: WorkflowFailureCode,
        val stepIndex: Int,
        override val message: String,
        cause: Throwable? = null
    ) : Exception(message, cause)
}
