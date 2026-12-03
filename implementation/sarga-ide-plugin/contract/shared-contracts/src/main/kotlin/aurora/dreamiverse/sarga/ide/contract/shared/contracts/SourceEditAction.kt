package aurora.dreamiverse.sarga.ide.contract.shared.contracts

sealed interface SourceEditAction {
    data class QuickFix(val fixId: String, val diagnosticId: String) : SourceEditAction
    data class Extract(val kind: DeclarationKind, val name: String, val destination: SourceSpan?) : SourceEditAction
    data class Inline(val symbolId: String, val usage: Usage) : SourceEditAction
    data class Move(val symbolId: String, val destination: SourceSpan) : SourceEditAction
    data class GenerateMembers(val typeSymbolId: String, val memberIds: List<String>) : SourceEditAction
    data class AddImports(val exportIds: List<String>, val reviewedPreviewRevision: String?) : SourceEditAction

    enum class DeclarationKind(val wireId: String) { VARIABLE("variable"), FUNCTION("function") }
    enum class Usage(val wireId: String) { SELECTED("selected"), ALL_IN_SCOPE("allInScope") }
}

data class SourceEditCandidate(val kind: String, val id: String, val label: String, val range: SourceSpan, val symbolId: String)
