package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Finds a canonical source within the selected project, then verifies operation declarations with Sarga. */
internal class SdkBuildItemSource(
    private val resolveType: (SourceSnapshot, String) -> Result<SourceSpan?>,
    private val sourceTarget: (ProjectSnapshot, String) -> Result<TargetModel>,
) {
    fun read(
        project: ProjectSnapshot,
        query: BuildItemSourceQuery,
    ): Result<SourceSpan> =
        try {
            require(project.workspace == query.workspace) { "Select the current Sarga project." }
            val root = Path.of(project.workspace.root).toRealPath()
            val gameTarget = query.gameTarget
            val location =
                when {
                    query.measurement != null -> measurement(root, query)
                    gameTarget != null -> nativeTarget(root, project, gameTarget)
                    else -> buildItem(root, project, query)
                }
            Result.success(location)
        } catch (failure: IOException) {
            sdkFailure("project.item-source", failure)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("project.item-source", failure)
        } catch (failure: IllegalStateException) {
            sdkFailure("project.item-source", failure)
        }

    private fun buildItem(
        root: Path,
        project: ProjectSnapshot,
        query: BuildItemSourceQuery,
    ): SourceSpan {
        val graph = SdkBuildHierarchy().read(project).sourceValue()
        val item =
            checkNotNull(graph.items.singleOrNull { it.id == query.itemId }) { "Select a current declared Sarga item." }
        return item.source?.let { authored(root, Path.of(it), "pipeline") } ?: operationSource(root, project, item)
    }

    private fun measurement(
        root: Path,
        query: BuildItemSourceQuery,
    ): SourceSpan {
        val selected = checkNotNull(query.measurement)
        require(
            selected.workspace == query.workspace,
        ) { "The measurement input belongs to a different project revision." }
        val measurements = SdkBuildMeasurements().read(selected).sourceValue()
        val choice =
            if (query.variant == null) {
                measurements.variants.firstOrNull()
            } else {
                measurements.variants.singleOrNull { it.binding.variant == query.variant }
            }
        val file = checkNotNull(choice) { "The selected measurement variant is no longer available." }
        return authored(root, Path.of(file.binding.variant), "measurement_id")
    }

    private fun nativeTarget(
        root: Path,
        project: ProjectSnapshot,
        requested: TargetRef,
    ): SourceSpan {
        val target = project.targets.singleOrNull { it.ref == requested && it.gameTarget != null }
        require(target != null) { "The native target is no longer available." }
        val file = SdkBuildScope.declarationsFile(root)
        val text = text(root, file)
        val selector = requested.sdkTargetId()
        val tokens = Regex("\"id\"\\s*:\\s*\"(${Regex.escape(selector)})\"")
        val match =
            checkNotNull(
                tokens
                    .findAll(text)
                    .singleOrNull()
                    ?.groups
                    ?.get(1),
            ) {
                "The native target does not have an exact authored declaration."
            }
        return span(file, text, Range(match.range.first, match.range.last + 1))
    }

    private fun operationSource(
        root: Path,
        project: ProjectSnapshot,
        item: BuildHierarchyItem,
    ): SourceSpan {
        val targetId = checkNotNull(item.targetId) { "The build item has no registered source target." }
        val owner =
            project.targets.singleOrNull { it.ref.sdkTargetId() == targetId }
                ?: sourceTarget(project, targetId).sourceValue()
        val name = checkNotNull(item.sourceType) { "Sarga did not expose a source type for this build item." }
        val parts = name.split('.')
        require(
            parts.all { part ->
                part.isNotEmpty() && Character.isJavaIdentifierStart(part.first()) &&
                    part.drop(1).all(Character::isJavaIdentifierPart)
            },
        ) {
            "The registered Sarga source type is invalid."
        }
        val candidates =
            owner.sources
                .flatMap { uri ->
                    parts.indices.map { offset ->
                        Path
                            .of(
                                uri,
                            ).resolve((parts.drop(offset).dropLast(1) + "${parts.last()}.sarga").joinToString("/"))
                    }
                }.distinct()
        val entries =
            candidates
                .filter { it.startsWith(root) && Files.isRegularFile(it, NOFOLLOW_LINKS) && it.toRealPath() == it }
                .mapNotNull { file ->
                    val input = SourceSnapshot(owner.ref, file.toUri(), 1, text(root, file))
                    val declaration = resolveType(input, name).sourceValue()?.takeIf { it.uri == input.uri }
                    declaration?.let { span(file, input.text, it.range) }
                }
        return checkNotNull(entries.singleOrNull()) { "Sarga could not resolve the exact authored operation source." }
    }

    private fun authored(
        root: Path,
        file: Path,
        key: String,
    ): SourceSpan {
        val text = text(root, file)
        val keyPattern = Regex("(?m)(?:^\\h*|[,{]\\h*)\"?(${Regex.escape(key)})\"?\\h*:")
        val location =
            keyPattern
                .find(text)
                ?.groups
                ?.get(1)
                ?.range
        val start = location?.first ?: 0
        return span(file, text, Range(start, start + if (location == null) 0 else key.length))
    }

    private fun text(
        root: Path,
        file: Path,
    ): String {
        require(file.startsWith(root) && file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            "The authored source is outside the selected project."
        }
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(SOURCE_LIMIT + 1) }
        require(bytes.size <= SOURCE_LIMIT) { "The authored source exceeds the supported document size." }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private fun span(
        file: Path,
        text: String,
        range: Range,
    ): SourceSpan =
        SourceSpan(
            file.toUri(),
            1,
            range,
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())),
        )

    private companion object {
        const val SOURCE_LIMIT = 4 * 1024 * 1024
    }
}

private fun <T> Result<T>.sourceValue(): T =
    when (this) {
        is Result.Success -> value
        is Result.Failure -> error(diagnostics.joinToString { it.message })
    }
