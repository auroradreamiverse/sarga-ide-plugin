package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Associates a saved stage output with its recorded input receipts.
 *
 * @property stageId The stage that produced the output.
 * @property outputId The output slot reported by the SDK, including retained inventory and logs.
 * @property receipt The exact selected output receipt and content digest.
 * @property dependencyReceiptIds The input or parent receipt identities reported by Sarga.
 */
data class PipelineReceiptLineage(
    val stageId: String,
    val outputId: String,
    val receipt: ArtefactRef,
    val dependencyReceiptIds: List<String>,
)
