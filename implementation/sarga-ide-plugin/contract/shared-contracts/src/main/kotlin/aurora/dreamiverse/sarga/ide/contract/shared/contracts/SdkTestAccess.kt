package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers, runs and compares selected native or Sarga test cases. */
interface SdkTestAccess : RetainedTestAccess {
    fun discover(target: TargetRef, build: ArtefactRef? = null): Result<List<TestCaseRef>>

    fun run(request: TestRunRequest): Operation<TestRunResult>

    /** Retries the exact failed or interrupted SDK cell in its original host. */
    fun retry(
        request: TestRunRequest,
        previous: TestCaseResult,
    ): Operation<TestRunResult>

    fun compare(request: ResultComparison): Result<ComparisonView>
}
