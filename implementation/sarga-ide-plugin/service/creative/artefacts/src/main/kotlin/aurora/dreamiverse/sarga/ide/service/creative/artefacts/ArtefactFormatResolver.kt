package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class ArtefactFormatResolver {
    fun interpret(view: ArtefactView, expected: ArtefactRef): Result<ArtefactView> {
        if (view.ref != expected) {
            val diagnostic = artefactDiagnostic("artefact.identity", "The returned view refers to a different output revision.")
            return Result.failure(listOf(diagnostic))
        }
        if (view.metadata["inspectionSchema"] == "1") return Result.success(view)

        val reason = artefactDiagnostic("artefact.metadata-only", "Structured inspection is unavailable for this saved output.")
            .copy(severity = "warning")
        return Result.success(summary(view).copy(diagnostics = view.diagnostics + reason))
    }

    fun summary(view: ArtefactView): ArtefactView =
        view.copy(entries = emptyList(), members = emptyList(), representation = null, reconstructed = false)
}

internal fun artefactDiagnostic(code: String, message: String): Diagnostic =
    Diagnostic(code, "error", message, null, null, null)
