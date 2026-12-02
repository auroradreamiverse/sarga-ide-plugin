package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes declared channels and approved delivery requests and receipts. */
interface DeliveryClientApi {
    fun channels(target: TargetRef): Result<List<DeliveryChannel>>
    fun prepare(request: DeliveryRequest): Result<DeliveryPlan>
    fun submit(plan: DeliveryPlan, grant: ActionGrant): Operation<DeliveryReceipt>
}
