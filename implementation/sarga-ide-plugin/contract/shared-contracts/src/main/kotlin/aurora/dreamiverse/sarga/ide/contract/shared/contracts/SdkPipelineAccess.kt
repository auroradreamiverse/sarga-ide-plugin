package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads a workflow projection and executes the selected eligible workflow or stage. */
interface SdkPipelineAccess {
    fun discover(query: PipelineQuery): Result<Page<PipelineEntry>>
    fun graph(request: PipelineRequest): Result<PipelineGraph>
    fun run(request: PipelineRequest): Operation<PipelineRun>
}
