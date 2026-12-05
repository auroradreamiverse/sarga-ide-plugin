package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Native engine and toolchain facts returned for an SDK build action. */
data class NativeBuildAction(
    /** Engine identifier from the published game target. */
    val engine: String,
    /** Engine build used for this native action. */
    val engineBaseline: String,
    /** Exact native role offered by the SDK. */
    val role: String,
    /** Revision of the SDK toolchain profile. */
    val toolchainRevision: String,
    /** Launch entries selected for the final native build. */
    val entryIds: List<String>,
    /** Slots that require an approved saved SDK receipt. */
    val inputIds: List<String>,
)
