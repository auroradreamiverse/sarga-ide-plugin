package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Joins a resolved target with source roots, dependencies, artefact roots and native profiles.
 *
 * @property kind The target kind reported by Gradle inspection, when available.
 * @property resourceOnly Whether the target was declared without executable source.
 * @property buildActions The installed SDK's build selections at the time this target was selected.
 * @property buildActionDiagnostics The SDK diagnostic when build action discovery failed for this target.
 */
data class TargetModel(
    val ref: TargetRef,
    val sources: List<Uri>,
    val outputs: List<Uri>,
    val dependencies: List<DependencyView>,
    val profileIds: List<String>,
    val capabilities: CapabilitySet,
    val kind: String? = null,
    val resourceOnly: Boolean? = null,
    val buildActions: List<BuildAction> = emptyList(),
    val buildActionDiagnostics: List<Diagnostic> = emptyList(),
    /** Native engine and role facts declared by Sarga for this target. */
    val gameTarget: PublishedGameTarget? = null,
)
