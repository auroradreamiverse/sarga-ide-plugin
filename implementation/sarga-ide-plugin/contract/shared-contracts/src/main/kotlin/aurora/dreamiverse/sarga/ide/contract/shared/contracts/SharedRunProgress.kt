package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.util.UUID

/** Read-only observation of the SDK's public Run, independently of its owner process. */
interface SharedRunAccess {
    /** Lists observable Runs admitted for the exact workspace and SDK. */
    fun listSharedRuns(target: TargetRef): Result<SharedRunCatalogue> = sharedRunUnavailable()

    /** Attaches a read-only replay to the selected Run UUID and cursor. */
    fun observeSharedRun(request: SharedRunSelection): Result<Operation<SharedRunRecord>> = sharedRunUnavailable()
}

/**
 * The canonical root and installed SDK that own the progress stream.
 *
 * @property root Canonical workspace URI used by the SDK host.
 * @property sdkRevision Exact SDK build revision.
 */
data class SharedRunScope(
    val root: Uri,
    val sdkRevision: String,
)

/**
 * A Run advertised by the SDK that can be observed independently.
 *
 * @property runId Native Run UUID.
 * @property kind SDK operation category.
 * @property target Registered target selector.
 * @property startedAt SDK process start time.
 */
data class SharedRunIdentity(
    val runId: UUID,
    val kind: String,
    val target: String,
    val startedAt: String,
)

/**
 * The Runs visible to one workspace and SDK pair.
 *
 * @property scope Workspace and SDK that supplied this catalogue.
 * @property items Observable Runs in the order reported by the SDK.
 */
data class SharedRunCatalogue(
    val scope: SharedRunScope,
    val items: List<SharedRunIdentity>,
)

/**
 * A request to replay a single Run.
 *
 * @property target IDE target used to bind the SDK host.
 * @property scope Scope returned by the catalogue.
 * @property runId Explicitly selected native Run.
 * @property afterSequence Last sequence already consumed, or zero for a fresh observation.
 * @property previousGraph Projection at the selected cursor, when resuming.
 */
data class SharedRunSelection(
    val target: TargetRef,
    val scope: SharedRunScope,
    val runId: UUID,
    val afterSequence: Long = 0,
    val previousGraph: SharedRunGraph? = null,
)

/**
 * An attached, sequenced or terminal record from a read-only observation.
 *
 * @property scope Workspace and SDK of the observed Run.
 * @property runId Native Run UUID.
 * @property sequence Native event sequence when the record is replayable.
 * @property attached Identity acknowledged by the SDK.
 * @property declaration New stage declaration.
 * @property removedStep Identity of a stage removed by the SDK.
 * @property update Current state and metric change for a stage.
 * @property exit Final native process outcome when delivered.
 * @property graph Projected graph after applying this record.
 */
data class SharedRunRecord(
    val scope: SharedRunScope,
    val runId: UUID,
    val sequence: Long? = null,
    val attached: SharedRunIdentity? = null,
    val declaration: SharedRunStep? = null,
    val removedStep: String? = null,
    val update: SharedRunUpdate? = null,
    val exit: SharedRunExit? = null,
    val graph: SharedRunGraph? = null,
)

/**
 * Projects the SDK runtime graph for a single invocation.
 *
 * @property scope Workspace and SDK that own the Run.
 * @property runId Native Run UUID.
 * @property lastSequence Last event applied to the graph.
 * @property stages Stages in SDK declaration order.
 * @property exit Final native outcome, once available.
 */
data class SharedRunGraph(
    val scope: SharedRunScope,
    val runId: UUID,
    val lastSequence: Long,
    val stages: List<SharedRunStage>,
    val exit: SharedRunExit? = null,
)

/**
 * One declared runtime stage and its latest progress.
 *
 * @property declaration Stage identity, ownership and dependencies.
 * @property update Latest progress supplied for the stage.
 */
data class SharedRunStage(
    val declaration: SharedRunStep,
    val update: SharedRunUpdate? = null,
)

/**
 * Stage ownership and relationships reported by the SDK.
 *
 * @property id Stage identifier within this Run.
 * @property label Human-readable stage label.
 * @property owner Stage owner reported by the SDK.
 * @property parentId Parent stage identity when this stage is nested.
 * @property dependencies Stage identifiers required by this stage.
 * @property aggregate Whether this stage groups progress from other stages.
 */
data class SharedRunStep(
    val id: String,
    val label: String,
    val owner: String,
    val parentId: String?,
    val dependencies: List<String>,
    val aggregate: Boolean,
)

/** Native stage states, including reused work and blocked dependents. */
enum class SharedRunState { WAITING, RUNNING, SUCCEEDED, REUSED, FAILED, BLOCKED, CANCELLED }

/**
 * The current state of a stage at a specific Run sequence.
 *
 * @property stepId Identity of the updated stage.
 * @property state Current state as reported by the SDK.
 * @property detail Optional progress explanation or failure detail.
 * @property elapsedMillis Elapsed stage time in milliseconds.
 * @property progress SDK counts when measurable.
 */
data class SharedRunUpdate(
    val stepId: String,
    val state: SharedRunState,
    val detail: String?,
    val elapsedMillis: Long,
    val progress: SharedRunCounts?,
)

/**
 * Optional measurable stage progress.
 *
 * @property completed Number of reported work units completed.
 * @property total Total work units when known.
 * @property unit Name of each counted unit.
 */
data class SharedRunCounts(
    val completed: Long?,
    val total: Long?,
    val unit: String?,
)

/**
 * The native Run outcome, independent of observer lifetime.
 *
 * @property exitCode Exit code returned by the owner process.
 * @property elapsedMillis Total Run time in milliseconds.
 */
data class SharedRunExit(
    val exitCode: Int,
    val elapsedMillis: Long,
)

private fun sharedRunUnavailable(): Result<Nothing> =
    Result.failure(
        listOf(
            Diagnostic(
                "run.progress-unavailable",
                "error",
                "This Sarga provider cannot observe shared Runs.",
                null,
                null,
                null,
            ),
        ),
    )
