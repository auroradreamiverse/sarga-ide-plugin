package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The exact live binding and mode presented by the editor before the SDK attaches. */
data class DebugAttachReview(
    val planId: String,
    val planRevision: String,
    val ownerGeneration: String,
    val runId: String,
    val buildFingerprint: String,
    val roleId: String,
    val destinationId: String,
    val processRef: String,
    val worldId: String?,
    val mode: String,
)

fun interface DebugAttachApproval {
    fun review(plan: DebugAttachReview): ActionGrant?
}
