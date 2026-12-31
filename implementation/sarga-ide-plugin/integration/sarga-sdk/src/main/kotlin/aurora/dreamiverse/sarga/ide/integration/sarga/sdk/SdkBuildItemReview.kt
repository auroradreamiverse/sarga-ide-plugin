package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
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
            val bindings = measurements(query, exact)
            val diagnostics =
                bindings
                    .filter { Path.of(it.variant) != Path.of(project.workspace.root).resolve(it.query.input) }
                    .map { binding ->
                        sdkDiagnostic(
                            "build.measurement-override-unavailable",
                            "The installed Sarga compiler does not admit a measurement override " +
                                "for ${binding.query.input}.",
                        )
                    }
            val pin =
                HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(
                        sdkIdeJson.writeValueAsBytes(listOf(query, exact, location, bindings)),
                    ),
                )
            Result.success(BuildItemReview(query, exact, location, bindings, pin, diagnostics, refreshScope))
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

    private fun measurements(
        query: BuildItemReviewQuery,
        item: BuildHierarchyItem,
    ): List<BuildMeasurementBinding> {
        val requested = query.measurements.associateBy { it.query.input }
        require(requested.size == query.measurements.size && requested.keys.all { it in item.measurementInputs }) {
            "The reviewed measurement does not belong to this build item."
        }
        return item.measurementInputs.map { input ->
            val request = BuildMeasurementQuery(query.target.workspace, item.selector, input)
            val variants = SdkBuildMeasurements().read(request).valueForReview().variants
            val choice = requested[input]
            val binding =
                if (choice == null) {
                    variants.firstOrNull()?.binding
                } else {
                    variants.singleOrNull { it.binding == choice }?.binding
                }
            requireNotNull(binding) {
                "The selected measurement revision changed. Review the current measurement file."
            }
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
