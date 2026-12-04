package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** SDK-published catalogue revision and available execution choices for a test case. */
data class NativeTestCase(
    /** Revision of the discovery page from which the selected case came. */
    val catalogueRevision: String,
    /** Native SDK modes admitted for this case. */
    val modes: List<String>,
    /** Native launch destination identities admitted for this case. */
    val destinationIds: List<String>,
    /** Retained build receipts eligible for this case in the selected workspace. */
    val eligibleBuildIds: List<String>,
    /** Declared source file when the SDK publishes its location. */
    val source: Uri? = null,
    val destinations: List<RunDestination> = emptyList(),
    val cellChoices: List<NativeTestChoice>? = null,
)

data class NativeTestChoice(
    val choiceId: String,
    val toolchainId: String,
    val toolchainRevision: String,
    val roles: List<String>,
    val destinationId: String,
    val destinationKind: String,
    val evidenceMode: String,
    val platform: String,
    val abi: String,
    val buildFormat: String,
    val buildReceiptId: String?,
    val buildDigest: String?,
    val availability: String,
    val prerequisites: List<Diagnostic>,
)
