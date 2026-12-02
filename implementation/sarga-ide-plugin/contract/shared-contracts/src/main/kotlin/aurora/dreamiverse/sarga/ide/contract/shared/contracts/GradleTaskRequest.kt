package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies a declared task and the model against which it was selected. */
data class GradleTaskRequest(
    val target: TargetRef,
    val taskPath: String,
    val arguments: List<String>,
    val grant: ActionGrant,
    val build: BuildRequest? = null,
)
