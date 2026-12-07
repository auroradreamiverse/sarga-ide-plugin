package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes saved pipeline operations that can be bound before a project target exists. */
interface PipelineSourceClientApi {
    /** Validates the selected saved pipeline definition without starting a run. */
    fun validatePipelineSource(source: PipelineSourceSelection): Result<List<Diagnostic>>

    /** Converts the exact reviewed pipeline definition. */
    fun convertPipelineSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef>
}
