package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects a Gradle module, target, SDK and resolved graph. Carries the dialect inherited from the project snapshot. */
data class TargetRef(
    val workspace: WorkspaceRef,
    val module: String,
    val target: String,
    val sdk: String,
    val graphFingerprint: String,
    val dialect: SourceDialect,
)
