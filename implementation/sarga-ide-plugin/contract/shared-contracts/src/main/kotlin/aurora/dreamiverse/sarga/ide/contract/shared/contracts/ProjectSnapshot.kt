package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Represents the resolved project dialect, imported graph and selected target. The same dialect applies to every target in this snapshot. */
data class ProjectSnapshot(
    val workspace: WorkspaceRef,
    val dialect: SourceDialect,
    val targets: List<TargetModel>,
    val active: TargetRef?,
    val problems: List<Diagnostic>,
    /** Canonical directories keyed by the SDK's published project paths. */
    val declaredModules: Map<String, Uri> = emptyMap(),
    val presentation: PresentationWorkspaceSnapshot? = null,
) {
    init {
        require(targets.all { it.ref.workspace == workspace && it.ref.dialect == dialect }) {
            "All targets must belong to this workspace revision and inherit its project dialect."
        }
        require(active == null || targets.any { it.ref == active }) {
            "The active target must be present in the project snapshot."
        }
        require(presentation == null || presentation.workspace == workspace)
    }
}
