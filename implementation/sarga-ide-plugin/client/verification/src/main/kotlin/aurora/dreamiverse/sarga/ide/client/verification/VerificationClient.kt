package aurora.dreamiverse.sarga.ide.client.verification

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.VerificationClientApi

/** Exposes test discovery, approved runs, and saved results to the editors. */
class VerificationClient(
    private val tests: TestingPort,
) : VerificationClientApi {
    override fun discover(target: TargetRef) = tests.discover(target)

    override fun discoverBuild(selection: TestBuildSelection) = tests.discoverBuild(selection)

    override fun retainedTests(matrix: ArtefactRef) = tests.retainedTests(matrix)

    override fun retainedTestCell(
        matrix: ArtefactRef,
        cellId: String,
    ) = tests.retainedTestCell(matrix, cellId)

    override fun run(request: TestRunRequest) = tests.run(request)

    override fun rerun(
        result: TestCaseResult,
        grant: ActionGrant,
    ) = tests.rerun(result, grant)

    override fun compare(request: ResultComparison) = tests.compare(request)
}
