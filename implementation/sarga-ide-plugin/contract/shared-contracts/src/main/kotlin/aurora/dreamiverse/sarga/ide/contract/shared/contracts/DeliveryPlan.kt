package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Freezes matched channel, package identities and prerequisites before confirmation.
 *
 * @property native Provider-specific plan details for an SDK-backed review.
 */
data class DeliveryPlan(
    val request: DeliveryRequest,
    val channel: DeliveryChannel,
    val fingerprint: String,
    val diagnostics: List<Diagnostic>,
    val approvalFingerprint: String = "",
    val native: NativeDeliveryPlan? = null,
)
