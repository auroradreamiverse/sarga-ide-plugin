package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Joins a resolved target with source roots, dependencies, artefact roots and native profiles. */
data class TargetModel(
    val ref: TargetRef,
    val sources: List<Uri>,
    val outputs: List<Uri>,
    val dependencies: List<DependencyView>,
    val profileIds: List<String>,
    val capabilities: CapabilitySet,
)
