package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourcePipelineUse
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Reads native receipt history and published pipeline links under a checked source selection. */
internal class SourceLineageReader(
    private val workspaces: SargaWorkspaceService,
    private val sources: LspActionSources,
    private val clients: SargaClientComposition,
) {
    fun receipts(query: ArtefactQuery): Result<Page<ArtefactView>> =
        if (query.selection?.sourceSelector == null) {
            selected(query.target, query.source) { _, _ ->
                clients.useClients(query.target) { it.creative.artefacts(query) }
            }
        } else {
            producerReceipts(query)
        }

    private fun producerReceipts(query: ArtefactQuery): Result<Page<ArtefactView>> {
        val pinned = query.source
        val producer = checkNotNull(query.selection)
        val file = pinned?.uri?.let(::localPath)?.let(sources::saved)
        if (pinned == null || file == null || pinned.contentDigest != file.span.contentDigest) return stale()
        return selected(query.target, file.span) { _, source ->
            when (val declarations = clients.sourceRunEntries(source.snapshot(query.target), null)) {
                is Result.Failure -> {
                    declarations
                }

                is Result.Success -> {
                    val entry =
                        declarations.value.singleOrNull {
                            it.selector == producer.sourceSelector && it.declaration.range == pinned.range
                        }
                    if (entry == null) {
                        stale()
                    } else {
                        val exact = source.pin(entry.declaration)
                        val scope = producer.copy(singleSourceDeclaration = declarations.value.size == 1)
                        clients.useClients(query.target) {
                            it.creative.artefacts(query.copy(source = exact, selection = scope))
                        }
                    }
                }
            }
        }
    }

    fun sourceFingerprint(
        workspace: WorkspaceRef,
        span: SourceSpan,
    ): Result<String> =
        when (val source = currentSource(workspace, span)) {
            is Result.Failure -> source
            is Result.Success -> Result.success(source.value.contentFingerprint())
        }

    fun pipelines(query: SourcePipelineQuery): Result<SourcePipelineUsePage> =
        selected(query.target, query.source) { target, source ->
            val receipts = readLinkedReceipts(query, target)
            val declarations = readDeclarations(query, source)
            combine(query.target, receipts, declarations)
        }

    private fun readLinkedReceipts(
        query: SourcePipelineQuery,
        target: TargetModel,
    ): Result<Page<ArtefactView>> {
        val prerequisite = capabilityDiagnostic(target, "receipts.list")
        return if (prerequisite == null) {
            val filter = ArtefactQuery(query.target, null, null, query.cursor, source = query.source)
            clients.useClients(query.target) { it.creative.artefacts(filter) }
        } else {
            Result.failure(listOf(prerequisite))
        }
    }

    private fun readDeclarations(
        query: SourcePipelineQuery,
        source: ResolvedActionSource,
    ): Result<List<SourcePipelineUse>> =
        if (query.cursor == null) {
            val ownsSource = workspaces.targetsFor(source.span.uri).any { it.ref == query.target }
            clients.sourcePipelineUses(source.snapshot(query.target), source.selection, ownsSource)
        } else {
            Result.success(emptyList())
        }

    private fun combine(
        target: TargetRef,
        receipts: Result<Page<ArtefactView>>,
        published: Result<List<SourcePipelineUse>>,
    ): Result<SourcePipelineUsePage> {
        val page = (receipts as? Result.Success)?.value
        val declarations = (published as? Result.Success)?.value.orEmpty()
        val failures =
            (published as? Result.Failure)?.diagnostics.orEmpty() + (receipts as? Result.Failure)?.diagnostics.orEmpty()
        return if (page == null && declarations.isEmpty()) {
            Result.failure(failures)
        } else {
            val recorded = page?.items.orEmpty().mapNotNull { producer(target, it) }
            Result.success(SourcePipelineUsePage(declarations + recorded, page?.next, failures))
        }
    }

    private fun producer(
        target: TargetRef,
        view: ArtefactView,
    ): SourcePipelineUse? {
        val pipeline = view.metadata["pipelineRef"]?.takeIf(String::isNotBlank)
        val revision = view.metadata["workflowGraphRevision"]?.takeIf(String::isNotBlank)
        return if (pipeline != null && revision != null && view.ref.receiptId != null) {
            SourcePipelineUse(
                pipeline,
                target,
                PipelineSourceRelation.PRODUCER,
                revision,
                view.metadata["stageId"],
                view.ref,
            )
        } else {
            null
        }
    }

    private fun <T> selected(
        target: TargetRef,
        selection: SourceSpan?,
        read: (TargetModel, ResolvedActionSource) -> Result<T>,
    ): Result<T> =
        when (val current = workspaces.requireTarget(target)) {
            is Result.Failure -> {
                current
            }

            is Result.Success -> {
                when (val source = selection?.let { currentSource(target.workspace, it) } ?: stale()) {
                    is Result.Failure -> {
                        source
                    }

                    is Result.Success -> {
                        val result = read(current.value, source.value)
                        if (sources.isCurrent(source.value) && workspaces.current(target.workspace) is Result.Success) {
                            result
                        } else {
                            stale()
                        }
                    }
                }
            }
        }

    private fun currentSource(
        workspace: WorkspaceRef,
        span: SourceSpan,
    ): Result<ResolvedActionSource> {
        val source = sources.current(span)
        return if (source != null && workspaces.projectFor(source.span.uri)?.workspace == workspace) {
            Result.success(source)
        } else {
            stale()
        }
    }

    private fun stale(): Result.Failure =
        workspaceFailure("actions.source-stale", "Select the current source revision in this project.")
}

internal data class SourcePipelineQuery(
    val target: TargetRef,
    val source: SourceSpan,
    val cursor: String? = null,
)

internal data class SourcePipelineUsePage(
    val items: List<SourcePipelineUse>,
    val next: String?,
    val diagnostics: List<Diagnostic>,
)
