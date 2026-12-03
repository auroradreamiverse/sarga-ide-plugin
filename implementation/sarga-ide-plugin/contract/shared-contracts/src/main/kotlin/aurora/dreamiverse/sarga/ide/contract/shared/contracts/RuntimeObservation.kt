package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Associates inspected values and effective settings with the live or recorded context.
 *
 * @property revision The native observation revision used to review a trace capture.
 * @property profile The enrolled runtime profile.
 * @property sources Source evidence reported for the selected checkpoint.
 * @property captureKinds Capture operations available for this live checkpoint.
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
    val observation: RuntimeObservationRef? = null,
    val availability: String? = null,
    val captureReviewRevisions: Map<String, String> = emptyMap(),
    val availableTopics: Set<String> = emptySet(),
    val gameRecords: List<RuntimeGameRecord> = emptyList(),
)

data class RuntimeObservationRef(
    val ownerGeneration: String,
    val binding: Map<String, String>,
    val sequence: Long,
    val profileId: String,
    val revision: String,
)

data class RuntimeGameRecord(
    val topic: String,
    val ordinal: Long,
    val entityId: String?,
    val values: Map<String, String>,
    val source: String?,
)
