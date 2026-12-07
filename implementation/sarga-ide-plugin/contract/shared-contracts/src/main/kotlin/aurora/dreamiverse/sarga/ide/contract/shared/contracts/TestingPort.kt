package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers, runs and compares selected tests and stored evidence. */
interface TestingPort {
    fun discover(target: TargetRef): Result<List<TestCaseRef>>

    /** Reads the native test catalogue for an exact retained build. */
    fun discoverBuild(selection: TestBuildSelection): Result<List<TestCaseRef>>

    /** Reopens the retry-eligible cells in a retained SDK test matrix. */
    fun retainedTests(matrix: ArtefactRef): Result<List<TestCaseResult>>

    /** Reopens the selected recorded test cell and reports its current retry eligibility. */
    fun retainedTestCell(
        matrix: ArtefactRef,
        cellId: String,
    ): Result<RetainedTestCell>

    fun run(request: TestRunRequest): Operation<TestRunResult>

    /** Repeats one approved failed or interrupted selection. */
    fun rerun(
        result: TestCaseResult,
        grant: ActionGrant,
    ): Operation<TestRunResult>

    fun compare(request: ResultComparison): Result<ComparisonView>
}
