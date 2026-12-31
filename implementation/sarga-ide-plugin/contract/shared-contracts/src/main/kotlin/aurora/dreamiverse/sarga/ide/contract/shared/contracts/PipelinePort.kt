package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Inspects a pipeline and starts explicitly requested eligible work. */
interface PipelinePort : SharedRunAccess {
    /** Reads published registration identities without starting or approving a workflow. */
    fun list(
        target: TargetRef,
        cursor: String?,
    ): Result<Page<PipelineEntry>> = pipelineSourceUnavailable("catalogue browsing")

    fun discover(query: PipelineQuery): Result<Page<PipelineEntry>>

    fun graph(request: PipelineRequest): Result<PipelineGraph>

    fun run(request: PipelineRequest): Operation<PipelineRun>

    /** Validates exact saved source without starting a pipeline run. */
    fun validateSource(source: PipelineSourceSelection): Result<List<Diagnostic>> =
        pipelineSourceUnavailable("validation")

    /** Converts reviewed saved source into the selected output file. */
    fun convertSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef> = pipelineSourceUnavailable("conversion")
}

internal fun pipelineSourceUnavailable(action: String): Result<Nothing> =
    Result.failure(
        listOf(
            Diagnostic(
                "pipeline.source-unavailable",
                "error",
                "The active Sarga provider does not expose pipeline source $action.",
                null,
                null,
                null,
            ),
        ),
    )
