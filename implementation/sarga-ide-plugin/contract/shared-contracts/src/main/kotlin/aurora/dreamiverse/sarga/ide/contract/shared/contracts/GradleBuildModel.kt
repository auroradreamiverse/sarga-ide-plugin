package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns a resolved Gradle graph and the declared per-target outputs. */
data class GradleBuildModel(
    val project: ProjectSnapshot,
    val taskPaths: List<String>,
    val outputRoots: List<Uri>,
    val outputsByTask: Map<String, List<Uri>> = emptyMap(),
)
