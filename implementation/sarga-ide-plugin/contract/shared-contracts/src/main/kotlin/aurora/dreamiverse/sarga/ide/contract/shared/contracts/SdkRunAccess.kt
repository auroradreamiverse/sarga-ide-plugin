package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers supported destinations and starts or observes the selected native session. */
interface SdkRunAccess : RunDestinationAccess {
    fun destinations(target: TargetRef): Result<List<RunDestination>>
    fun resolve(request: LaunchRequest): Result<LaunchPlan>
    fun launch(plan: LaunchPlan, grant: ActionGrant): Operation<RunSession>
    fun stop(run: RunRef): Result<Unit>
    fun resumeInputs(run: RunRef): Result<LaunchRequest>
}
