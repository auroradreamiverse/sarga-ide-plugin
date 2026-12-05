package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Retains the reported product identity, outputs, role, profile and reuse decision. */
data class BuildOutput(
    val request: BuildRequest,
    val primary: ArtefactRef?,
    val produced: List<ArtefactRef>,
    val reused: Boolean,
    val diagnostics: List<Diagnostic>,
)
