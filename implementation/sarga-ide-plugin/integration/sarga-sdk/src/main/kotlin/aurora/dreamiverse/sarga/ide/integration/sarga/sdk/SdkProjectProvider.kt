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
        if ("ide" in channel.commands) {
            when (val editor = editorCapabilities(target)) {
                is Result.Failure -> {
                    editorFeatures.values.forEach { gaps[it] = editor.diagnostics.first() }
                }

                is Result.Success -> {
                    editor.value.forEach { operation ->
                        available.add(operation)
                        val feature = editorFeatures.getValue(operation)
                        available.add(feature)
                        gaps.remove(feature)
                    }
                }
            }
        }
        return Result.success(CapabilitySet(available, gaps, channel.revision))
    }

    private fun editorCapabilities(target: TargetRef): Result<Set<String>> =
        when (
            val reply =
                channel.ide.request(
                    target,
                    "capabilities.list",
                    mapOf("operationIds" to editorFeatures.keys.toList()),
                )
        ) {
            is Result.Failure -> {
                reply
            }

            is Result.Success -> {
                val supported =
                    reply.value.path("items").mapNotNull { item ->
                        val id = item.path("operationId").asText()
                        id.takeIf { it in editorFeatures && item.path("state").asText() == "supported" }
                    }
                Result.success(supported.toSet())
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
    ): Result<SemanticContext> =
        if ("ide" in channel.commands) {
            SdkEditorCompletion(channel.ide).symbols(source, offset)
        } else {
            channel.unsupported("contextual symbol lookup")
        }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> =
        if ("ide" in
            channel.commands
        ) {
            SdkEditorNavigation(channel.ide).navigate(query)
        } else {
            channel.unsupported("source navigation")
        }

    override fun edit(query: SourceQuery): Result<EditPlan> =
        if ("ide" in
            channel.commands
        ) {
            SdkEditorEdits(channel.ide).preview(query)
        } else {
            channel.unsupported("source refactoring")
        }

    override fun docs(query: DocQuery): Result<Page<DocumentationEntry>> =
        channel.unsupported("structured documentation lookup")

    override fun browseDocs(request: DocumentationViewRequest): Operation<DocumentationView> =
        channel.documentation.browse(request)

    override fun closeDocs(view: DocumentationView): Result<Unit> = channel.documentation.close(view)

    private companion object {
        val editorFeatures =
            mapOf(
                "editor.analyze" to "source analysis",
                "editor.complete" to "contextual completion",
                "editor.navigate" to "source navigation",
                "editor.describe" to "source descriptions",
                "editor.edits.preview" to "editor edit previews",
            )
    }
}
