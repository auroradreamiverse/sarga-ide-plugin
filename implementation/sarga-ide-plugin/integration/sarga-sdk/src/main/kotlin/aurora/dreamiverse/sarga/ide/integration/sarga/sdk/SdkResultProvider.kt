package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDeliveryAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkTestAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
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

    override fun discover(target: TargetRef): Result<List<TestCaseRef>> = tests.discover(target)

    override fun discoverBuild(selection: TestBuildSelection): Result<List<TestCaseRef>> =
        tests.discover(selection.target, selection.build)

    override fun retainedTests(matrix: ArtefactRef): Result<List<TestCaseResult>> = tests.retained(matrix)

    override fun retainedTestCell(
        matrix: ArtefactRef,
        cellId: String,
    ): Result<RetainedTestCell> = tests.retainedCell(matrix, cellId)

    override fun run(request: TestRunRequest): Operation<TestRunResult> = tests.run(request)

    override fun retry(
        request: TestRunRequest,
        previous: TestCaseResult,
    ): Operation<TestRunResult> = tests.retry(request, previous)

    override fun compare(request: ResultComparison): Result<ComparisonView> = evidence.compare(request)

    override fun channels(target: TargetRef): Result<List<DeliveryChannel>> = deliveryPlanning.channels(target)

    override fun prepare(request: DeliveryRequest): Result<DeliveryPlan> = deliveryPlanning.prepare(request)

    override fun submit(
        plan: DeliveryPlan,
        grant: ActionGrant,
    ): Operation<DeliveryReceipt> = deliverySubmission.submit(plan, grant)

    override fun status(receipt: DeliveryReceipt): Result<DeliveryReceipt> = deliverySubmission.status(receipt)
}
