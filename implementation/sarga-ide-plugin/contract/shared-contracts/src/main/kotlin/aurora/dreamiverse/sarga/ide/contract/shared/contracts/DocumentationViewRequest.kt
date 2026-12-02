package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the target and optional resolved module directory for its native documentation site. */
data class DocumentationViewRequest(val target: TargetRef, val moduleDirectory: Uri? = null)
