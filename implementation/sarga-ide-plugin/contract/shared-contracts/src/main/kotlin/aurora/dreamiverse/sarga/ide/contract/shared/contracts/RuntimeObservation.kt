package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Associates inspected values and effective settings with the live or recorded context.
 *
 * @property revision The native observation revision used to review a trace capture.
 * @property profile The enrolled runtime profile.
 * @property sources Source evidence reported for the selected checkpoint.
 * @property captureKinds Capture operations available for this checkpoint.
 * @property availability SDK-reported live, retained or saved checkpoint availability.
 * @property captureReviewRevisions SDK-issued revisions for the available capture selections.
 * @property availableTopics Topics reported by the SDK for the selected observation.
 * @property gameRecords Ordered game facts for the requested topic and entity scope.
 * @property captureOptions Reviewed capture choices and per-choice prerequisites from the SDK.
 */
data class RuntimeObservation(
    val run: RunRef,
    val world: String?,
    val mode: String,
    val sequence: Long,
    val values: List<InspectionValue>,
    val entity: String? = null,
    val settings: Map<String, String> = emptyMap(),
    val revision: String? = null,
    val profile: String? = null,
    val sources: List<DebugSourceEvidence> = emptyList(),
    val captureKinds: List<String> = emptyList(),
    val availability: String? = null,
    val captureReviewRevisions: Map<String, String>? = null,
    val availableTopics: Set<String> = emptySet(),
    val gameRecords: List<RuntimeGameRecord> = emptyList(),
    val captureOptions: List<RuntimeCaptureOption> = emptyList(),
)
