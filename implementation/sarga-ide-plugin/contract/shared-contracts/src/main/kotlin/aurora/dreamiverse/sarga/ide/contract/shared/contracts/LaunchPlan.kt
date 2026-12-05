package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Pins the matched destination, selected build and resolved launch inputs. */
data class LaunchPlan(
    val request: LaunchRequest,
    val destination: RunDestination,
    val resolvedBuild: ArtefactRef?,
    val prerequisites: List<Diagnostic>,
    /** The SDK requires an installation receipt before starting this launch. */
    val installRequired: Boolean = false,
)
