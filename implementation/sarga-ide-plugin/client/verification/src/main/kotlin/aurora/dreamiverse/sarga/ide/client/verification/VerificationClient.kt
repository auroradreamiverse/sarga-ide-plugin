package aurora.dreamiverse.sarga.ide.client.verification

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestMatrixQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.VerificationClientApi

class VerificationClient(private val tests: TestingPort) : VerificationClientApi {
    override fun discover(target: TargetRef, build: ArtefactRef?) = tests.discover(target, build)
    override fun run(request: TestRunRequest) = tests.run(request)
    override fun rerun(result: TestCaseResult, grant: ActionGrant) = tests.rerun(result, grant)
    override fun openMatrix(query: TestMatrixQuery) = tests.openMatrix(query)

    override fun compare(request: ResultComparison) = tests.compare(request)
}
