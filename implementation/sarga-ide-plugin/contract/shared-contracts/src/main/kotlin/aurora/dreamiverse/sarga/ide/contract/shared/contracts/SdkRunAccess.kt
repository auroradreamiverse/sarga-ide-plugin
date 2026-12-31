package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers supported destinations and starts or observes the selected native session. */
interface SdkRunAccess : RunDestinationAccess {
    fun destinations(target: TargetRef): Result<List<RunDestination>>

    fun resolve(request: LaunchRequest): Result<LaunchPlan>

    /** Starts the exact runtime session reviewed by the caller. */
    fun launch(
        plan: LaunchPlan,
        grant: ActionGrant,
    ): Operation<RunSession>

    /** Invokes a declared producer using the installed SDK public Run command. */
    fun runAuthored(request: AuthoredRunRequest): Operation<AuthoredRunOutcome> =
        throw UnsupportedOperationException("The selected provider does not offer an authored Run.")

    fun stop(run: RunRef): Result<Unit>
    fun resumeInputs(run: RunRef): Result<LaunchRequest>
}
