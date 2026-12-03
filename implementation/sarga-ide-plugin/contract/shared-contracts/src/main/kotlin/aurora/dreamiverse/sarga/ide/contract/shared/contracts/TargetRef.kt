package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a Gradle module, target, SDK and resolved graph. Carries the dialect inherited from the project snapshot.
 *
 * @property moduleRoot The imported Gradle module directory, when supplied by the model.
 */
data class TargetRef(
    val workspace: WorkspaceRef,
    val module: String,
    val target: String,
    val sdk: String,
    val graphFingerprint: String,
    val dialect: SourceDialect,
    val moduleRoot: Uri? = null,
)
