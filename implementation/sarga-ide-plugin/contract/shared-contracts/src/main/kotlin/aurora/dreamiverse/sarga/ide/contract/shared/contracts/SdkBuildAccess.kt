package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Validates or builds the selected target and emits native stage outcomes. */
interface SdkBuildAccess : BuildActionAccess {
    fun check(request: BuildRequest): Result<List<Diagnostic>>
    fun build(request: BuildRequest): Operation<BuildOutput>
}
