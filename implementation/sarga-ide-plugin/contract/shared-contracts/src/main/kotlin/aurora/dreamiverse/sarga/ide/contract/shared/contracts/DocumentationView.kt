package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies the selected SDK's running local documentation site. */
data class DocumentationView(val id: String, val target: TargetRef, val url: Uri, val sdkRevision: String)
