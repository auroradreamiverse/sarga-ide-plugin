package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Validates or produces a target output through the selected build provider. */
interface BuildPort : BuildActionAccess {
    fun validate(request: BuildRequest): Result<List<Diagnostic>>
    fun build(request: BuildRequest): Operation<BuildOutput>
}
