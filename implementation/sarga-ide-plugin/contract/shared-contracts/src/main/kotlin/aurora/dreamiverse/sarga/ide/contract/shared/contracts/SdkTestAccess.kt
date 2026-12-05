package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers, runs and compares selected native or Sarga test cases. */
interface SdkTestAccess {
    fun discover(target: TargetRef): Result<List<TestCaseRef>>

    /** Discovers native tests and exact cells for the verified retained build. */
    fun discoverBuild(selection: TestBuildSelection): Result<List<TestCaseRef>>

    /** Reopens the retry-eligible cells in a retained SDK test matrix. */
    fun retainedTests(matrix: ArtefactRef): Result<List<TestCaseResult>>

    /** Reopens the selected recorded test cell and reports its current retry eligibility. */
    fun retainedTestCell(
        matrix: ArtefactRef,
        cellId: String,
    ): Result<RetainedTestCell>

    fun run(request: TestRunRequest): Operation<TestRunResult>

    /** Retries the exact failed or interrupted SDK cell in its original host. */
    fun retry(
        request: TestRunRequest,
        previous: TestCaseResult,
    ): Operation<TestRunResult>

    fun compare(request: ResultComparison): Result<ComparisonView>
}
