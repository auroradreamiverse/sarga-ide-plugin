package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries native acceptance, evidence and output identity from the chosen provider. */
data class DeliveryReceipt(
    val plan: DeliveryPlan,
    val status: String,
    val receipt: ArtefactRef?,
    val evidence: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
)
