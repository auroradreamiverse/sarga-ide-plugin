package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Validates launch selections and starts or observes run sessions. */
interface RunPort : RunDestinationAccess {
    fun destinations(target: TargetRef): Result<List<RunDestination>>
    fun resolve(request: LaunchRequest): Result<LaunchPlan>

    /** Launches the resolved plan after the action grant has been verified. */
    fun launch(
        plan: LaunchPlan,
        grant: ActionGrant,
    ): Operation<RunSession>

    /** Reads the recorded phase and evidence of the exact selected run. */
    fun status(run: RunRef): Result<RunSession>

    fun stop(run: RunRef): Result<Unit>
    fun resumeInputs(run: RunRef): Result<LaunchRequest>
}
