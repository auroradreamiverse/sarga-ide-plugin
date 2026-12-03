package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The saved trace and exact operation approved before opening Unreal Insights. */
data class RuntimeInsightsPlan(
    val receipt: ArtefactRef,
    val observation: RuntimeObservationRef,
    val reviewRevision: String,
)

data class RuntimeInsightsHandoff(val receipt: ArtefactRef, val uri: Uri, val processRef: String)
