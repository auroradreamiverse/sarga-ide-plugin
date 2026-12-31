package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Correlates native stage results and actual outputs with the selected graph revision.
 *
 * @property stageReceipts Receipts reported by each stage, including inputs reused from earlier native operations.
 * @property receiptLineage The stage, output and durable receipt dependencies reported by Sarga.
 * @property launch Owner identity for a public CLI invocation, when available.
 * @property outcome Original paths and exit code from the public CLI process.
 */
data class PipelineRun(
    val graph: PipelineGraph?,
    val pipeline: ArtefactRef,
    val states: Map<String, OperationPhase>,
    val evidence: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val stageReceipts: Map<String, List<ArtefactRef>> = emptyMap(),
    val receiptLineage: List<PipelineReceiptLineage> = emptyList(),
    val launch: PublicPipelineLaunch? = null,
    val outcome: PublicPipelineOutcome? = null,
)

/**
 * Identity of the public CLI child owned by the IDE workflow.
 *
 * @property workspaceRoot Canonical root passed to the child CLI.
 * @property sdkHandle Installed launcher selected for this workspace.
 * @property selector Exact registered pipeline selector.
 */
data class PublicPipelineLaunch(
    val workspaceRoot: Uri,
    val sdkHandle: String,
    val selector: String,
    /** Present only after the SDK supplies a structured identity on the owned child's status stream. */
    val observation: SharedRunIdentity? = null,
)

/**
 * Outcome of the public CLI process.
 *
 * @property exitCode Status returned by the CLI.
 * @property outputPaths File URIs reported by the invocation, in their original order.
 * @property log Combined standard output and error for this invocation.
 */
data class PublicPipelineOutcome(
    val exitCode: Int,
    val outputPaths: List<Uri>,
    val log: ArtefactRef,
)
