package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

/** Joins published run declarations with types proved by SDK source navigation. */
internal class SdkSourceRunEntries(
    private val channel: SdkConnection,
) {
    fun read(
        source: SourceSnapshot,
        selection: Range?,
    ): Result<List<SourceRunEntry>> =
        try {
            val scope = SdkBuildScope.resolve(source.target)
            val project = SdkPublishedProject.open(scope.root)
            val operations = publishedOperations(project?.runDeclarations(), scope.target.sdkTargetId())
            if (operations.isEmpty()) {
                Result.success(emptyList())
            } else {
                readCurrent(source, selection, checkNotNull(project), operations)
            }
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.source-run-declarations", failure)
        } catch (failure: IOException) {
            sdkFailure("sdk.source-run-declarations", failure)
        }

    private fun readCurrent(
        source: SourceSnapshot,
        selection: Range?,
        project: SdkPublishedProject,
        operations: List<PublishedOperation>,
    ): Result<List<SourceRunEntry>> =
        when (val analysed = SdkEditorAnalysis(channel).outline(source)) {
            is Result.Failure -> analysed
            is Result.Success -> bind(source, selectTypes(analysed.value.outline, selection), project, operations)
        }

    private fun bind(
        source: SourceSnapshot,
        outline: List<SourceMatch>,
        project: SdkPublishedProject,
        operations: List<PublishedOperation>,
    ): Result<List<SourceRunEntry>> {
        val candidates =
            operations
                .flatMap { it.classes() }
                .distinct()
                .filter { name -> outline.any { it.label == name.substringAfterLast('.') } }
        val verified = mutableMapOf<String, SourceMatch>()
        for (name in candidates) {
            when (val found = resolveType(source, name)) {
                is Result.Failure -> {
                    return found
                }

                is Result.Success -> {
                    val type = outline.singleOrNull { it.source == found.value }
                    if (type != null) verified[name] = type
                }
            }
        }
        return if (project.isCurrent()) {
            Result.success(operations.flatMap { it.project(verified) })
        } else {
            sdkFailure("sdk.source-run-stale", "The published run declarations changed while resolving the source.")
        }
    }

    private fun resolveType(
        source: SourceSnapshot,
        qualifiedName: String,
    ): Result<SourceSpan?> {
        // Ask the SDK to resolve a type reference in an unsaved overlay. The qualified name is
        // read from the published registration and validated before it enters the overlay.
        val name = "SargaIdeLookup" + UUID.randomUUID().toString().replace("-", "")
        val uri = Path.of(source.uri).resolveSibling("$name.sarga").toUri()
        val java = source.target.dialect == SourceDialect.JAVA
        val prefix = if (java) "final class $name { private " else "private val sargaIdeBinding: "
        val suffix = if (java) " value; }" else "? = null"
        val probe = SourceSnapshot(source.target, uri, source.version, prefix + qualifiedName + suffix)
        val offset = prefix.length + qualifiedName.lastIndexOf('.') + 1
        val query = SourceQuery(probe, "typeDefinition", offset, null, null, null, relatedDocuments = listOf(source))
        return when (val navigation = SdkEditorNavigation(channel).navigate(query)) {
            is Result.Failure -> {
                navigation
            }

            is Result.Success -> {
                val match = navigation.value.items.singleOrNull { it.kind == "type" && it.source.uri == source.uri }
                Result.success(match?.source)
            }
        }
    }

    private fun publishedOperations(
        run: JsonNode?,
        target: String,
    ): List<PublishedOperation> =
        run
            ?.get("operations")
            ?.let { rows ->
                require(rows.isArray) { "Sarga published an invalid operation list." }
                rows
                    .mapNotNull { item ->
                        val declaration = item.required("declaration")
                        val owner = selector(declaration.required("modelTarget"))
                        if (owner == target) {
                            PublishedOperation(
                                selector(declaration.required("task")),
                                qualifiedType(item, "class"),
                                qualifiedType(item, "planEntry"),
                                declaration.path("instance").path("instanceId").textValue(),
                            )
                        } else {
                            null
                        }
                    }.also { operations ->
                        require(operations.distinctBy(PublishedOperation::selector).size == operations.size) {
                            "Sarga published duplicate operation selectors."
                        }
                    }
            }.orEmpty()

    private fun selector(record: JsonNode): String {
        val module = sdkIdeText(record, "projectPath")
        val local = sdkIdeText(record, "localId")
        require(module.startsWith(':') && ':' !in local) { "Sarga published an invalid operation selector." }
        return module.trimEnd(':') + ":" + local
    }

    private fun qualifiedType(
        item: JsonNode,
        key: String,
    ): String? =
        item.get(key)?.let {
            val value = sdkIdeText(item, key)
            require(
                value.split('.').all { part ->
                    part.isNotEmpty() && Character.isJavaIdentifierStart(part.first()) &&
                        part.drop(1).all(Character::isJavaIdentifierPart)
                },
            ) { "Sarga published an invalid qualified class name." }
            value
        }

    private fun selectTypes(
        outline: List<SourceMatch>,
        selection: Range?,
    ): List<SourceMatch> {
        val types = outline.filter { it.kind == "type" }
        if (selection == null) return types
        val caret = selection.start == selection.end
        val enclosing =
            types.filter { match ->
                val range = match.declaration?.range ?: match.source.range
                if (caret) {
                    selection.start in range.start until range.end
                } else {
                    range.start < selection.end && range.end > selection.start
                }
            }
        return if (caret) {
            enclosing
                .minByOrNull { it.declaration?.range?.let { range -> range.end - range.start } ?: Int.MAX_VALUE }
                ?.let(::listOf)
                .orEmpty()
        } else {
            enclosing
        }
    }

    private data class PublishedOperation(
        val selector: String,
        val origin: String?,
        val plan: String?,
        val instanceId: String?,
    ) {
        fun classes(): List<String> = listOfNotNull(origin, plan).distinct()

        fun project(verified: Map<String, SourceMatch>): List<SourceRunEntry> =
            classes().mapNotNull { name ->
                val match = verified[name] ?: return@mapNotNull null
                SourceRunEntry(selector, name, match.source, plan == name, origin == name, plan != null, instanceId)
            }
    }
}
