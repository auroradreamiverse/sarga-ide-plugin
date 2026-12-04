package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes tests, attributable results and comparisons to both editor adapters. */
interface VerificationClientApi : RetainedTestAccess {
    fun discover(target: TargetRef, build: ArtefactRef? = null): Result<List<TestCaseRef>>
    fun run(request: TestRunRequest): Operation<TestRunResult>
    fun rerun(result: TestCaseResult, grant: ActionGrant): Operation<TestRunResult>
    fun compare(request: ResultComparison): Result<ComparisonView>
}
