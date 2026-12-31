package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads a workflow projection and executes the selected eligible workflow or stage. */
interface SdkPipelineAccess : SharedRunAccess {
    /** Standalone actions in the selected SDK command catalogue. */
    val sourceActions: Set<PipelineSourceAction>
        get() = emptySet()

    /** Reads published registration identities without starting or approving a workflow. */
    fun list(
        target: TargetRef,
        cursor: String?,
    ): Result<Page<PipelineEntry>> = pipelineSourceUnavailable("catalogue browsing")

    fun discover(query: PipelineQuery): Result<Page<PipelineEntry>>
    fun graph(request: PipelineRequest): Result<PipelineGraph>
    fun run(request: PipelineRequest): Operation<PipelineRun>

    /** Validates the selected saved source using the installed SDK. */
    fun validateSource(source: PipelineSourceSelection): Result<List<Diagnostic>> =
        pipelineSourceUnavailable("validation")

    /** Converts the approved source revision using the installed SDK. */
    fun convertSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef> = pipelineSourceUnavailable("conversion")
}
