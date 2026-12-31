package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Starts the exact saved producer using its approved public CLI cache policy.
 * @property review Exact source and inputs reviewed before execution.
 * @property grant Workspace authorization for this producer and cache mode.
 * @property refreshScope Canonical project cache root for Cold, or null for Warm.
 */
data class AuthoredRunRequest(
    val review: BuildItemReview,
    val grant: ActionGrant,
    val refreshScope: Uri? = null,
) {
    /** The target that owns the reviewed producer. */
    val target: TargetRef get() = review.query.target

    /** Warm has no refresh scope. Cold binds approval to the scope shown in the editor. */
    val approvalFingerprint: String get() = cacheApprovalFingerprint(review.fingerprint, refreshScope)
}

/**
 * Result from the public CLI for an authored producer.
 * @property refreshScope Cache root actually refreshed by the requested command, or null for Warm.
 * @property outputPaths Output paths reported on the completed CLI invocation.
 * @property log Combined output and error for the exact invocation.
 */
data class AuthoredRunOutcome(
    val refreshScope: Uri?,
    val outputPaths: List<Uri>,
    val log: ArtefactRef,
)
