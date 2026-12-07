package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourcePipelineUse
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.nio.file.Path

/** Reads explicit pipeline inputs and verified model-instance bindings from the published run declarations. */
internal class SdkSourcePipelineUses(
    private val channel: SdkConnection,
) {
    fun read(
        source: SourceSnapshot,
        selection: Range?,
        ownsSource: Boolean,
    ): Result<List<SourcePipelineUse>> =
        try {
            val scope = SdkBuildScope.resolve(source.target)
            val project = SdkPublishedProject.open(scope.root)
            val run = project?.runDeclarations()
            if (run == null) {
                Result.success(emptyList())
            } else {
                links(source, selection, ownsSource, checkNotNull(project), scope, run)
            }
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.source-pipelines", failure)
        } catch (failure: IOException) {
            sdkFailure("sdk.source-pipelines", failure)
        }

    private fun links(
        source: SourceSnapshot,
        selection: Range?,
        ownsSource: Boolean,
        project: SdkPublishedProject,
        scope: SdkBuildScope,
        run: JsonNode,
    ): Result<List<SourcePipelineUse>> {
        val path = Path.of(source.uri)
        val rows = run.get("pipelines")?.let { run.items("pipelines").toList() }.orEmpty()
        val owner = scope.target.sdkTargetId()
        val modelLinks = rows.filter { modelSlots(it, owner).isNotEmpty() }
        val instances =
            if (ownsSource && modelLinks.isNotEmpty()) {
                when (val declarations = SdkSourceRunEntries(channel).read(source, selection)) {
                    is Result.Failure -> return declarations
                    is Result.Success -> declarations.value.mapNotNull { it.instanceId }.toSet()
                }
            } else {
                emptySet()
            }
        val uses =
            rows.mapNotNull { row ->
                val relation = relation(row, scope.root, path, owner, instances)
                relation?.let { SourcePipelineUse(sdkIdeText(row, "id"), source.target, it) }
            }
        return if (project.isCurrent()) {
            Result.success(uses.distinct())
        } else {
            sdkFailure(
                "sdk.source-run-stale",
                "The published pipeline declarations changed while resolving the source.",
            )
        }
    }

    private fun relation(
        row: JsonNode,
        root: Path,
        source: Path,
        owner: String,
        instances: Set<String>,
    ): PipelineSourceRelation? =
        when {
            selectPath(root, row.path("source").textValue()) == source -> PipelineSourceRelation.DEFINITION

            optionalItems(row, "inputs").any {
                selectPath(root, it.path("path").textValue()) == source
            } -> PipelineSourceRelation.CONSUMER

            boundInstance(row, owner, instances) -> PipelineSourceRelation.CONSUMER

            else -> null
        }

    private fun boundInstance(
        row: JsonNode,
        target: String,
        instances: Set<String>,
    ): Boolean {
        val slots = modelSlots(row, target)
        return optionalItems(row, "bindings").any { binding ->
            binding.path("modelSlot").textValue() in slots && binding.path("instanceId").textValue() in instances
        }
    }

    private fun modelSlots(
        row: JsonNode,
        target: String,
    ): Set<String> =
        row
            .path("models")
            .properties()
            .filter { (_, model) ->
                (model.textValue() ?: model.path("target").textValue()) == target
            }.map { it.key }
            .toSet()

    private fun optionalItems(
        row: JsonNode,
        field: String,
    ): List<JsonNode> = row.get(field)?.let { row.items(field).toList() }.orEmpty()

    private fun selectPath(
        root: Path,
        value: String?,
    ): Path? {
        val path = value?.let(Path::of) ?: return null
        return if (path.isAbsolute || path != path.normalize()) null else root.resolve(path)
    }
}
