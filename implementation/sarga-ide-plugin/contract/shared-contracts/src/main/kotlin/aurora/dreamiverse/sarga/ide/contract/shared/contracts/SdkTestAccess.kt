package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers, runs and compares selected native or Sarga test cases. */
interface SdkTestAccess {
    fun discover(target: TargetRef): Result<List<TestCaseRef>>
    fun run(request: TestRunRequest): Operation<TestRunResult>
    fun compare(request: ResultComparison): Result<ComparisonView>
}
