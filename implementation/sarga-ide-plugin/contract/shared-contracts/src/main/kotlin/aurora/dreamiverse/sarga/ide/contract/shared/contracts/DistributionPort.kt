package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads eligible packages and channels and submits an explicitly approved delivery. */
interface DistributionPort {
    fun channels(target: TargetRef): Result<List<DeliveryChannel>>
    fun prepare(request: DeliveryRequest): Result<DeliveryPlan>
    fun submit(plan: DeliveryPlan, grant: ActionGrant): Operation<DeliveryReceipt>
}
