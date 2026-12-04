package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers, runs and compares selected tests and stored evidence. */
interface TestingPort : RetainedTestAccess {
    fun discover(target: TargetRef, build: ArtefactRef? = null): Result<List<TestCaseRef>>
    fun run(request: TestRunRequest): Operation<TestRunResult>
    fun rerun(result: TestCaseResult, grant: ActionGrant): Operation<TestRunResult>
    fun compare(request: ResultComparison): Result<ComparisonView>
}
