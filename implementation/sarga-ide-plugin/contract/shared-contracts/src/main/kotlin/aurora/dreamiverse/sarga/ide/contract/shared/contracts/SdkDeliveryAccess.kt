package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads eligible outputs and declared channels, prepares delivery and returns its native receipt. */
interface SdkDeliveryAccess {
    fun channels(target: TargetRef): Result<List<DeliveryChannel>>
    fun prepare(request: DeliveryRequest): Result<DeliveryPlan>
    fun submit(plan: DeliveryPlan, grant: ActionGrant): Operation<DeliveryReceipt>
}
