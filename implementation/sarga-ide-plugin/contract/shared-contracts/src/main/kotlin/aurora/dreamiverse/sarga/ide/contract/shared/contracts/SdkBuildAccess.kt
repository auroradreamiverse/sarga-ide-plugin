package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Validates or builds the selected target and emits native stage outcomes. */
interface SdkBuildAccess : BuildActionAccess {
    fun check(request: BuildRequest): Result<List<Diagnostic>>

    fun build(request: BuildRequest): Operation<BuildOutput>

    /** Opens the SDK receipt host for a workspace that already enrolled an external producer. */
    fun prepareGradlePublication(target: TargetRef): Result<Unit> = Result.success(Unit)
}
