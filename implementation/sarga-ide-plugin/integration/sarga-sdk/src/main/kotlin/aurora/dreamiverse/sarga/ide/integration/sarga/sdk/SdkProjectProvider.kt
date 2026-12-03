package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterFile
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal class SdkProjectProvider(
    private val channel: SdkConnection,
) : SdkProjectAccess,
    SdkLanguageAccess {
    override fun capabilities(target: TargetRef): Result<CapabilitySet> {
        if (target.workspace !=
            channel.workspace
        ) {
            return sdkFailure("sdk.workspace", "The SDK binding is for another project revision.")
        }
        val available = (channel.commands + channel.installedModules).toMutableSet()
        val gaps =
            setOf(
                "source analysis",
                "contextual completion",
                "source navigation",
                "semantic tokens",
                "refactoring",
                "runtime debug",
                "visual inspection",
                "typed pipeline graph",
                "structured documentation lookup",
                "typed asset catalogue",
                "native asset conversion",
                "native asset handoff",
                "typed storyboard catalogue",
                "board-scoped storyboard production",
                "typed media preview",
                "range rendering",
                "device testing",
                "delivery",
            ).associateWith {
                sdkDiagnostic("sdk.unsupported", "The installed Sarga SDK has no public CLI operation for $it.")
            }.toMutableMap()
        if (target.dialect == SourceDialect.JAVA) {
            gaps["java authoring"] =
                sdkDiagnostic("sdk.unsupported", "The installed Sarga SDK has no public Java authoring command.")
        }
        val analysis = if ("ide" in channel.commands) editorAnalysisCapability(target) else null
        if (analysis is Result.Success && analysis.value) {
            gaps.remove("source analysis")
            available.add("editor.analyze")
        }
        if (analysis is Result.Failure) gaps["source analysis"] = analysis.diagnostics.first()
        return Result.success(CapabilitySet(available, gaps, channel.revision))
    }

    private fun editorAnalysisCapability(target: TargetRef): Result<Boolean> =
        when (
            val reply =
                channel.ide.request(
                    target,
                    "capabilities.list",
                    mapOf("operationIds" to listOf("editor.analyze")),
                )
        ) {
            is Result.Failure -> {
                reply
            }

            is Result.Success -> {
                val entry = reply.value.path("items").singleOrNull()
                Result.success(
                    entry?.path("operationId")?.asText() == "editor.analyze" &&
                        entry.path("state").asText() == "supported",
                )
            }
        }

    override fun prepareScaffold(request: ScaffoldRequest): Result<List<StarterFile>> {
        if (request.workspace != channel.workspace) {
            return sdkFailure("sdk.workspace", "Prepare the starter from the active workspace.")
        }
        return SdkProjectStarter.prepare(request.name) { scratch, arguments ->
            channel.execute(arguments, directory = scratch)
        }
    }

    override fun analyse(source: SourceSnapshot): Result<AnalysisResult> =
        if ("ide" in
            channel.commands
        ) {
            SdkEditorAnalysis(channel.ide).analyse(source)
        } else {
            channel.unsupported("live source analysis")
        }

    override fun symbols(
        source: SourceSnapshot,
        offset: Int,
    ): Result<SemanticContext> = channel.unsupported("contextual symbol lookup")

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> = channel.unsupported("source navigation")

    override fun edit(query: SourceQuery): Result<EditPlan> = channel.unsupported("source refactoring")

    override fun docs(query: DocQuery): Result<Page<DocumentationEntry>> =
        channel.unsupported("structured documentation lookup")

    override fun browseDocs(request: DocumentationViewRequest): Operation<DocumentationView> =
        channel.documentation.browse(request)

    override fun closeDocs(view: DocumentationView): Result<Unit> = channel.documentation.close(view)
}
