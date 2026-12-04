package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestMatrixQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult

internal class SdkResultProvider(
    channel: SdkConnection,
) : SdkTestAccess,
    SdkDeliveryAccess {
    private val tests = SdkTesting(channel)
    private val evidence = SdkTestEvidence(channel)
    private val deliveryPlanning = SdkDeliveryPlanning(channel)
    private val deliverySubmission = SdkDeliverySubmission(channel)

    override fun discover(target: TargetRef, build: ArtefactRef?): Result<List<TestCaseRef>> = tests.discover(target, build)

    override fun run(request: TestRunRequest): Operation<TestRunResult> = tests.run(request)

    override fun retry(
        request: TestRunRequest,
        previous: TestCaseResult,
    ): Operation<TestRunResult> = tests.retry(request, previous)

    override fun openMatrix(query: TestMatrixQuery) = evidence.openMatrix(query)

    override fun compare(request: ResultComparison): Result<ComparisonView> = evidence.compare(request)

    override fun channels(target: TargetRef): Result<List<DeliveryChannel>> = deliveryPlanning.channels(target)

    override fun prepare(request: DeliveryRequest): Result<DeliveryPlan> = deliveryPlanning.prepare(request)

    override fun submit(
        plan: DeliveryPlan,
        grant: ActionGrant,
    ): Operation<DeliveryReceipt> = deliverySubmission.submit(plan, grant)
}
