package aurora.dreamiverse.sarga.ide.client.delivery

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DistributionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class DeliveryClient(private val distribution: DistributionPort) : DeliveryClientApi {
    override fun channels(target: TargetRef) = distribution.channels(target)
    override fun prepare(request: DeliveryRequest) = distribution.prepare(request)

    override fun submit(
        plan: DeliveryPlan,
        grant: ActionGrant,
    ) = distribution.submit(plan, grant)

    override fun status(receipt: DeliveryReceipt) = distribution.status(receipt)
}
