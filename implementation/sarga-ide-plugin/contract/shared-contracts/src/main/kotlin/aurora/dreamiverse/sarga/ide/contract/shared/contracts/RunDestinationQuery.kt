package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the target and optional receipt for native destination discovery.
 *
 * @property target The current editor target.
 * @property build The exact artefact to filter destinations against, when available.
 * @property legacyOnly Restricts selection to the standalone command used by existing workflows.
 * @property entry The entry selected from the exact SDK receipt.
 * @property role The role requested from destination discovery.
 */
data class RunDestinationQuery(
    val target: TargetRef,
    val build: ArtefactRef? = null,
    val legacyOnly: Boolean = false,
    val entry: String? = null,
    val role: String? = null,
)
