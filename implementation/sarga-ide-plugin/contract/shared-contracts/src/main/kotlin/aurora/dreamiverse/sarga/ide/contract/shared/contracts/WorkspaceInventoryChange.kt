package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * A change inside an existing workspace.
 * @property workspace The published workspace revision to which the change applies.
 * @property sections The stable wire names of the affected inventory sections.
 * @property sequence Monotonic sequence within a workspace session.
 */
data class WorkspaceInventoryChange(
    val workspace: WorkspaceRef,
    val sections: Set<String>,
    val sequence: Long,
)

/** Branches that may change without replacing their project graph. */
enum class WorkspaceInventorySection {
    PIPELINES,
    STORYBOARDS,
    ASSETS,
    RESULTS,
    TESTS,
}
