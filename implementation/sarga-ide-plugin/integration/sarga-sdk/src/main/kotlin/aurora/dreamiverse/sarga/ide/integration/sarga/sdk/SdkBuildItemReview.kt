package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunItemPlacement
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reviews a declared compile selector and the current authored inputs before approval. */
internal class SdkBuildItemReview(
    private val refreshScope: Uri?,
    private val publicRun: Boolean,
    private val source: (BuildItemSourceQuery) -> Result<SourceSpan>,
) {
    fun read(
        project: ProjectSnapshot,
        query: BuildItemReviewQuery,
    ): Result<BuildItemReview> =
        try {
            val hierarchy = SdkBuildHierarchy().read(project).valueForReview()
            val item = hierarchy.items.singleOrNull { it.id == query.itemId }
            val exact = requireNotNull(item) { "Select a current registered build item." }
            require(owns(project, query, exact)) { "The selected target does not own this build item." }
            val location = source(BuildItemSourceQuery(project.workspace, exact.id)).valueForReview()
            requireNotNull(location.contentDigest) { "The SDK did not return an exact authored source revision." }
            val placement = runPlacement(hierarchy, query, exact)
            val declarations = measurementDeclarations(hierarchy, query, exact, placement)
            val bindings = measurements(query, declarations)
            val operation = if (query.runScope == null) "compiler" else "Run operation"
            val diagnostics =
                bindings
                    .filter { Path.of(it.variant) != Path.of(project.workspace.root).resolve(it.query.input) }
                    .map { binding ->
                        sdkDiagnostic(
                            "build.measurement-override-unavailable",
                            "The installed Sarga $operation does not admit a measurement override " +
                                "for ${binding.query.input}.",
                        )
                    }
            val pin =
                HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(
                        sdkIdeJson.writeValueAsBytes(listOf(query, exact, location, bindings, placement)),
                    ),
                )
            val cliRun = publicRun && exact.kind != BuildHierarchyKind.OPERATION
            val scope = refreshScope.takeIf { cliRun || query.runScope == null }
            Result.success(
                BuildItemReview(query, exact, location, bindings, pin, diagnostics, scope, placement, cliRun),
            )
        } catch (failure: IOException) {
            sdkFailure("build.item-review", failure)
        } catch (failure: IllegalStateException) {
            sdkFailure("build.item-review", failure)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("build.item-review", failure)
        }

    private fun owns(
        project: ProjectSnapshot,
        query: BuildItemReviewQuery,
        item: BuildHierarchyItem,
    ): Boolean {
        if (project.targets.none { it.ref == query.target } || item.kind == BuildHierarchyKind.GAME_TARGET) return false
        val targetId = query.target.sdkTargetId()
        return if (item.kind != BuildHierarchyKind.PIPELINE) {
            item.targetId == targetId
        } else {
            val path = item.source?.let(Path::of)
            val owner =
                project.declaredModules.entries
                    .filter { (_, directory) -> path?.startsWith(Path.of(directory)) == true }
                    .maxByOrNull { (_, directory) -> Path.of(directory).nameCount }
            path != null && (owner?.key == query.target.module || targetId in item.libraryTargets)
        }
    }

    private fun runPlacement(
        graph: BuildHierarchy,
        query: BuildItemReviewQuery,
        item: BuildHierarchyItem,
    ): RunItemPlacement? {
        val pipelineId = query.runScope?.pipelineId
        val stageId = query.runScope?.stageId
        require((pipelineId == null) == (stageId == null)) { "Select an exact pipeline and stage together." }
        if (pipelineId == null) return null
        val pipeline = graph.items.singleOrNull { it.id == pipelineId && it.kind == BuildHierarchyKind.PIPELINE }
        requireNotNull(pipeline) { "Select a current registered pipeline." }
        val step = pipeline.stages.singleOrNull { it.id == stageId && it.itemId == item.id }
        requireNotNull(step) { "The selected pipeline stage no longer uses this producer." }
        val location = source(BuildItemSourceQuery(query.target.workspace, pipelineId)).valueForReview()
        requireNotNull(location.contentDigest) { "The pipeline did not resolve to a saved source revision." }
        return RunItemPlacement(pipeline, location, step)
    }

    private fun measurementDeclarations(
        graph: BuildHierarchy,
        query: BuildItemReviewQuery,
        item: BuildHierarchyItem,
        placement: RunItemPlacement?,
    ): List<BuildMeasurementQuery> {
        val byId = graph.items.associateBy(BuildHierarchyItem::id)
        val seen = linkedSetOf<BuildHierarchyItem>()

        fun collect(producer: BuildHierarchyItem) {
            if (seen.add(producer) && query.runScope != null) {
                val owners = producer.inputProducers + producer.stages.map { it.itemId }
                owners.mapNotNull(byId::get).forEach(::collect)
            }
        }
        collect(item)
        if (placement != null) {
            val stages = placement.pipeline.stages.associateBy { it.id }
            val dependencies = mutableSetOf<String>()

            fun upstream(id: String) {
                if (dependencies.add(id)) {
                    val dependency = stages[id]
                    dependency?.let { byId[it.itemId] }?.let(::collect)
                    dependency?.dependencies?.forEach(::upstream)
                }
            }
            placement.stage.dependencies.forEach(::upstream)
        }
        return seen
            .flatMap { producer ->
                producer.measurementInputs.map { input ->
                    BuildMeasurementQuery(query.target.workspace, producer.selector, input)
                }
            }.distinct()
    }

    private fun measurements(
        query: BuildItemReviewQuery,
        inputs: List<BuildMeasurementQuery>,
    ): List<BuildMeasurementBinding> {
        val requested = query.measurements.associateBy(BuildMeasurementBinding::query)
        require(requested.size == query.measurements.size && requested.keys.all { it in inputs }) {
            "The reviewed measurement does not belong to this selection."
        }
        return inputs.map { input ->
            val variants = SdkBuildMeasurements().read(input).valueForReview().variants
            val choice = requested[input]
            val binding =
                if (choice ==
                    null
                ) {
                    variants.firstOrNull()?.binding
                } else {
                    variants.singleOrNull { it.binding == choice }?.binding
                }
            requireNotNull(
                binding,
            ) { "The selected measurement revision changed. Review the current measurement file." }
        }
    }

    companion object {
        fun unchanged(review: BuildItemReview): Boolean {
            val root = Path.of(review.query.target.workspace.root).toRealPath()
            val source = Path.of(review.source.uri)
            return matches(root, source, review.source.contentDigest) &&
                review.measurements.all { binding ->
                    binding.digest.algorithm == "sha256" &&
                        matches(root, Path.of(binding.variant), binding.digest.digest)
                }
        }

        private fun matches(
            root: Path,
            file: Path,
            digest: String?,
        ): Boolean =
            digest != null && file.startsWith(root) && Files.isRegularFile(file) &&
                file.toRealPath() == file && artefactDigest(file) == digest
    }
}

private fun <T> Result<T>.valueForReview(): T =
    when (this) {
        is Result.Success -> value
        is Result.Failure -> error(diagnostics.joinToString("\n") { it.message })
    }
