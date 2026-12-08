package io.github.darkryh.katalyst.transactions.workflow

import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the lifecycle and state of workflows.
 *
 * Tracks:
 * - Workflow start/completion
 * - Success/failure status
 * - Which operation failed (for recovery)
 * - Error messages for debugging
 */
interface WorkflowStateManager {

    /**
     * Start a new workflow.
     *
     * Called at the beginning of a transaction.
     *
     * @param workflowId Unique workflow identifier
     * @param workflowName Human-readable name (e.g., "user_registration")
     */
    suspend fun startWorkflow(workflowId: String, workflowName: String)

    /**
     * Mark workflow as successfully completed.
     *
     * Called when all operations succeeded.
     *
     * @param workflowId Workflow ID
     */
    suspend fun commitWorkflow(workflowId: String)

    /**
     * Mark workflow as failed.
     *
     * Called when an operation fails and rollback is needed.
     *
     * @param workflowId Workflow ID
     * @param failedAtOperation Index of operation that failed
     * @param error Error message
     */
    suspend fun failWorkflow(
        workflowId: String,
        failedAtOperation: Int,
        error: String
    )

    /**
     * Mark workflow as undone.
     *
     * Called when all operations have been successfully undone.
     *
     * @param workflowId Workflow ID
     */
    suspend fun markAsUndone(workflowId: String)

    /**
     * Claims a failed workflow. The default preserves legacy non-atomic recovery.
     * Override this method for atomic claims, or the timestamped overload to also reclaim expired claims.
     */
    suspend fun claimFailedWorkflow(workflowId: String): Boolean {
        if (legacyClaimLogged.compareAndSet(false, true)) {
            LoggerFactory.getLogger(WorkflowStateManager::class.java).info(
                "Using legacy non-atomic workflow recovery claims. Override claimFailedWorkflow for atomic claims."
            )
        }
        return true
    }

    /** Claims a failed or expired workflow and records the timestamp of the new claim. */
    suspend fun claimFailedWorkflow(workflowId: String, claimedAt: Long, reclaimBefore: Long): Boolean =
        claimFailedWorkflow(workflowId)


    /** Records that a claimed workflow requires manual intervention. */
    suspend fun markRecoveryFailed(workflowId: String) {}

    /** Records manual intervention only if the timestamp still identifies the current claim. */
    suspend fun markRecoveryFailed(workflowId: String, claimedAt: Long) = markRecoveryFailed(workflowId)

    /**
     * Get current state of a workflow.
     *
     * @param workflowId Workflow ID
     * @return Workflow state, or null if not found
     */
    suspend fun getWorkflowState(workflowId: String): WorkflowState?

    /**
     * Get all failed workflows that need recovery.
     *
     * Used by recovery job to identify workflows needing undo.
     *
     * @return List of failed workflows
     */
    suspend fun getFailedWorkflows(): List<WorkflowState>

    /**
     * Returns a stable keyset page of failed workflows without materializing the
     * complete recovery backlog. Implementations backed by a database should
     * override this method with a bounded query.
     */
    suspend fun getFailedWorkflowsPage(
        limit: Int,
        after: WorkflowPageCursor? = null,
    ): List<WorkflowState> {
        require(limit > 0) { "limit must be positive" }
        return getFailedWorkflows()
            .asSequence()
            .sortedWith(compareBy(WorkflowState::createdAt, WorkflowState::workflowId))
            .filter { state ->
                after == null || state.createdAt > after.createdAt ||
                    (state.createdAt == after.createdAt && state.workflowId > after.workflowId)
            }
            .take(limit)
            .toList()
    }

    /** Lists failed workflows and any recovery claims expired at the given epoch milliseconds. */
    suspend fun getRecoverableWorkflowsPage(
        limit: Int,
        after: WorkflowPageCursor?,
        reclaimBefore: Long,
    ): List<WorkflowState> = getFailedWorkflowsPage(limit, after)

    /**
     * Delete old workflow state records (for cleanup/archival).
     *
     * @param beforeTimestamp Delete records created before this timestamp (millis)
     * @return Number of records deleted
     */
    suspend fun deleteOldWorkflows(beforeTimestamp: Long): Int
}

data class WorkflowPageCursor(val createdAt: Long, val workflowId: String)

/**
 * Current state of a workflow
 */
data class WorkflowState(
    val workflowId: String,
    val workflowName: String,
    val status: WorkflowStatus,
    val totalOperations: Int = 0,
    val failedAtOperation: Int? = null,
    val errorMessage: String? = null,
    val createdAt: Long,
    val completedAt: Long? = null
)

/**
 * Status of a workflow
 */
enum class WorkflowStatus {
    STARTED,      // Workflow started
    COMMITTED,    // All operations completed successfully
    FAILED,       // An operation failed, rollback needed
    UNDONE,       // All operations successfully undone
    FAILED_UNDO,  // Undo failed, manual intervention needed
    /** A recovery worker has claimed the workflow. */
    RECOVERING
}

private val legacyClaimLogged = AtomicBoolean(false)
