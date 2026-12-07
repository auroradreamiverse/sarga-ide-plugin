package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan

internal class ArtefactFormatResolver {
    fun reviewPage(
        query: ArtefactQuery,
        page: Page<ArtefactView>,
    ): Result<Page<ArtefactView>> {
        if (page.revision.isBlank() || page.items.any { !matches(query, it) }) {
            val diagnostic =
                artefactDiagnostic(
                    "artefact.scope",
                    "The returned outputs do not match the selected target and filters.",
                )
            return Result.failure(listOf(diagnostic))
        }
        val items = page.items.filter { view -> query.source?.let { matchesSource(it, view) } != false }
        return Result.success(page.copy(items = items.map(::summary)))
    }

    fun interpret(
        view: ArtefactView,
        expected: ArtefactRef,
    ): Result<ArtefactView> {
        if (view.ref != expected) {
            val diagnostic =
                artefactDiagnostic("artefact.identity", "The returned view refers to a different output revision.")
            return Result.failure(listOf(diagnostic))
        }
        return if (view.metadata["inspectionSchema"] == "1" || view.projection != null) {
            Result.success(view)
        } else {
            val reason =
                artefactDiagnostic(
                    "artefact.metadata-only",
                    "Structured inspection is unavailable for this saved output.",
                )
            Result.success(summary(view).copy(diagnostics = view.diagnostics + reason))
        }
    }

    fun summary(view: ArtefactView): ArtefactView =
        view.copy(entries = emptyList(), members = emptyList(), representation = null, reconstructed = false)

    private fun matchesSource(
        source: SourceSpan,
        view: ArtefactView,
    ): Boolean {
        val recorded = view.ref.source?.takeIf { it.uri == source.uri }
        if (recorded?.contentDigest != null && source.contentDigest != null) {
            return recorded.contentDigest == source.contentDigest
        }
        return recorded != null || source.uri in view.sources || source.uri in
            view.ref.buildEvidence
                ?.sources
                .orEmpty()
    }

    private fun matches(
        query: ArtefactQuery,
        view: ArtefactView,
    ): Boolean {
        val ref = view.ref
        val expected =
            mapOf(
                "operationId" to query.operationId,
                "producerId" to query.producerId,
                "stageId" to query.stageId,
                "variantId" to query.variantId,
                "toolchainId" to query.toolchainId,
            )
        val producer = query.producer
        val producerMatches = producer == null || producer == ref.producer || producer == ref.nativeOperationId
        val formatMatches = query.format == null || query.format == ref.format
        val selected = query.target == ref.target && formatMatches && producerMatches
        return selected && expected.all { (key, value) -> value == null || view.metadata[key] == value }
    }
}

internal fun artefactDiagnostic(
    code: String,
    message: String,
): Diagnostic = Diagnostic(code, "error", message, null, null, null)
