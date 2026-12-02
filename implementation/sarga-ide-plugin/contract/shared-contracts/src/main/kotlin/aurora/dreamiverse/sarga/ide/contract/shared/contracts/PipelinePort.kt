package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Inspects a pipeline and starts explicitly requested eligible work. */
interface PipelinePort {
    fun discover(query: PipelineQuery): Result<Page<PipelineEntry>>
    fun graph(request: PipelineRequest): Result<PipelineGraph>
    fun run(request: PipelineRequest): Operation<PipelineRun>
}
