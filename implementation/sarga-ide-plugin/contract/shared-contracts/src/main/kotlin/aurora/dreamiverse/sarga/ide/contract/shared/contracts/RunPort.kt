package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Validates launch selections and starts or observes run sessions. */
interface RunPort : RunDestinationAccess {
    fun destinations(target: TargetRef): Result<List<RunDestination>>
    fun resolve(request: LaunchRequest): Result<LaunchPlan>
    fun launch(plan: LaunchPlan, grant: ActionGrant): Operation<RunSession>
    fun stop(run: RunRef): Result<Unit>
    fun resumeInputs(run: RunRef): Result<LaunchRequest>
}
