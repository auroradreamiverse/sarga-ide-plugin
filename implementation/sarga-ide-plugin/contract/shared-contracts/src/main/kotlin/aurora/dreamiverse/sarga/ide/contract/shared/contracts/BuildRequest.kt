package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the exact target and the requested validated build action.
 *
 * @property declaredAction The SDK catalogue selection approved for a native build.
 */
data class BuildRequest(
    val target: TargetRef,
    val variant: String,
    val role: String,
    val platform: String,
    val architecture: String,
    val profile: String?,
    val action: String,
    val grant: ActionGrant,
    val declaredAction: BuildAction? = null,
    val inputReceipts: Map<String, BuildInputReceipt> = emptyMap(),
) {
    /** The input identity the editor reviewed for this build. */
    val approvalFingerprint: String get() = declaredAction?.approvalFingerprint(inputReceipts) ?: target.graphFingerprint
}
