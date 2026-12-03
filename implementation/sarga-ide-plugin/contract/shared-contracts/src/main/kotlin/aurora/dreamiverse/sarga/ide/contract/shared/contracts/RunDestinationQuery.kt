package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the target and optional receipt for native destination discovery.
 *
 * @property target The current editor target.
 * @property build The exact artefact to filter destinations against, when available.
 * @property legacyOnly Restricts selection to the standalone command used by existing workflows.
 */
data class RunDestinationQuery(
    val target: TargetRef,
    val build: ArtefactRef? = null,
    val legacyOnly: Boolean = false,
)
