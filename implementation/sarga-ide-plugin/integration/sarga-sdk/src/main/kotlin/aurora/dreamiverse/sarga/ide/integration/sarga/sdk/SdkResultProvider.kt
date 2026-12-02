package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDeliveryAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkTestAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult

internal class SdkResultProvider(private val channel: SdkConnection) :
    SdkTestAccess, SdkDeliveryAccess {
    override fun discover(target: TargetRef): Result<List<TestCaseRef>> =
        channel.unsupported("typed test discovery")

    override fun run(request: TestRunRequest): Operation<TestRunResult> =
        channel.unsupportedOperation("native test cases and destination matrix execution")

    override fun compare(request: ResultComparison): Result<ComparisonView> =
        channel.unsupported("structured test or performance evidence comparison")

    override fun channels(target: TargetRef): Result<List<DeliveryChannel>> =
        channel.unsupported("delivery channel and release operations")

    override fun prepare(request: DeliveryRequest): Result<DeliveryPlan> =
        channel.unsupported("delivery channel and release operations")

    override fun submit(plan: DeliveryPlan, grant: ActionGrant): Operation<DeliveryReceipt> =
        channel.unsupportedOperation("delivery channel and release operations")
}
