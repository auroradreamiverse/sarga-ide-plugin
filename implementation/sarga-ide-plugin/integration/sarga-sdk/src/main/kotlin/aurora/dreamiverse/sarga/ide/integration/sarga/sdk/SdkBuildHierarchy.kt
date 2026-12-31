package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyStage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineAuthoredTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Joins published run declarations with the project's admitted targets without running a build. */
internal class SdkBuildHierarchy(
    private val reader: SdkPipelineGraphReader = SdkPipelineGraphReader(),
) {
    fun read(snapshot: ProjectSnapshot): Result<BuildHierarchy> =
        try {
            val root = Path.of(snapshot.workspace.root).toRealPath()
            val published = SdkPublishedProject.open(root)
            if (published == null) {
                Result.success(BuildHierarchy(emptyList()))
            } else {
                val hierarchy = read(published, snapshot.targets)
                require(
                    published.isCurrent(),
                ) { "Sarga changed the project registrations while reading the hierarchy." }
                Result.success(hierarchy)
            }
        } catch (failure: IOException) {
            sdkFailure("project.build-hierarchy", failure)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("project.build-hierarchy", failure)
        } catch (failure: IllegalStateException) {
            sdkFailure("project.build-hierarchy", failure)
        }

    private fun read(
        project: SdkPublishedProject,
        targets: List<TargetModel>,
    ): BuildHierarchy {
        val declarations = project.runDeclarations()
        val diagnostics = mutableListOf<Diagnostic>()
        val operations = declarations?.path("operations").orEmpty().associatePublished { operation(it) }
        val pipelines =
            declarations?.path("pipelines").orEmpty().associatePublished { pipeline(project, it, diagnostics) }
        for (item in operations.values) {
            val bindingIds = item.references.mapNotNull { operations[referenceSelector(it)]?.id }
            item.uses += bindingIds.filterNot { it == item.id }
        }
        val directProducers = operations.values.associate { it.id to it.uses.toList() }
        val buildTargets = operations.values.groupBy(Item::targetId)
        for (item in pipelines.values) connect(item, pipelines, operations, buildTargets)
        val games = targets.filter { it.gameTarget != null }.map { game(it, operations.values) }
        val items = operations.values + pipelines.values + games
        val byId = items.associateBy(Item::id)
        val reverse =
            items
                .flatMap { consumer -> consumer.uses.map { producer -> producer to consumer.id } }
                .groupBy({ it.first }, { it.second })
        val rows =
            items.map { item ->
                BuildHierarchyItem(
                    item.id,
                    item.selector,
                    item.kind,
                    item.targetId,
                    item.source,
                    item.sourceType,
                    item.outputs,
                    item.uses.filter(byId::containsKey),
                    reverse[item.id].orEmpty(),
                    item.placements,
                    item.measurementInputs,
                    if (item.kind == BuildHierarchyKind.PIPELINE) item.references else emptyList(),
                    directProducers[item.id].orEmpty(),
                )
            }
        return BuildHierarchy(rows, diagnostics)
    }

    private fun operation(record: JsonNode): Item {
        val declaration = record.required("declaration")
        val selector = publishedRunSelector(declaration.required("task"))
        val target = publishedRunSelector(declaration.required("modelTarget"))
        val kind =
            when (record.path("role").textValue()) {
                "assembly" -> BuildHierarchyKind.ASSEMBLY
                "component" -> BuildHierarchyKind.COMPONENT
                else -> BuildHierarchyKind.OPERATION
            }
        return Item(
            namespace = "operation",
            selector = selector,
            kind = kind,
            targetId = target,
            sourceType = record.path("class").textValue() ?: record.path("planEntry").textValue(),
            outputs = declaration.path("outputs").mapNotNull { it.path("outputKey").textValue() },
            measurementInputs = declaredMeasurementInputs(record),
            references =
                declaration.path("inputs").mapNotNull { binding ->
                    val source = binding.path("source")
                    source
                        .path("ref")
                        .get("producer")
                        ?.takeIf {
                            source.path("kind").textValue() == "executionArtifact"
                        }?.let(::publishedRunSelector)
                },
        )
    }

    private fun pipeline(
        project: SdkPublishedProject,
        row: JsonNode,
        diagnostics: MutableList<Diagnostic>,
    ): Item {
        val selector = publishedRunSelector(row.required("id"))
        val file = source(project, selector, row.path("source").textValue())
        val graph =
            file?.takeIf { it.fileName.toString().substringAfterLast('.') in YAML_SUFFIXES }?.let {
                runCatching { reader.read(it, ArtefactRef(it.toUri(), "yaml", selector, null, null, null)) }
                    .getOrElse { failure ->
                        if (failure !is IOException && failure !is RuntimeException) throw failure
                        diagnostics.add(
                            sdkDiagnostic("project.build-hierarchy-pipeline", "$selector: ${failure.message}"),
                        )
                        null
                    }
            }
        val steps =
            graph
                ?.nodes
                .orEmpty()
                .mapNotNull { node -> node.authoredTarget?.let { node.id to it } }
                .toMap()
        return Item(
            namespace = "pipeline",
            selector = selector,
            kind = BuildHierarchyKind.PIPELINE,
            source = file?.toUri(),
            outputs = graph?.exports.orEmpty().map { it.id },
            measurementInputs = pipelineMeasurementInputs(row),
            references = row.path("libraries").map(::publishedRunSelector),
            steps = steps,
            dependencies = graph?.dependencies.orEmpty(),
        )
    }

    private fun connect(
        item: Item,
        pipelines: Map<String, Item>,
        operations: Map<String, Item>,
        operationOwners: Map<String?, List<Item>>,
    ) {
        for (selector in item.references) item.uses += operationOwners[selector].orEmpty().map(Item::id)
        val resolved =
            item.steps
                .mapNotNull { (stage, declared) ->
                    val selector = referenceSelector(declared.selector, item.selector)
                    val operation =
                        if (declared.kind == BuildHierarchyKind.PIPELINE) pipelines[selector] else operations[selector]
                    operation?.let {
                        if (it.kind == BuildHierarchyKind.OPERATION) it.kind = declared.kind
                        stage to it
                    }
                }.toMap()
        item.uses += resolved.values.map(Item::id).filterNot { it == item.id }
        item.placements =
            resolved.map { (id, operation) ->
                BuildHierarchyStage(id, item.steps.getValue(id).selector, operation.id, item.dependencies[id].orEmpty())
            }
        for ((consumer, dependencies) in item.dependencies) {
            val owned = resolved[consumer] ?: continue
            owned.uses += dependencies.mapNotNull { resolved[it]?.id }.filterNot { it == owned.id }
        }
    }

    private fun game(
        target: TargetModel,
        operations: Collection<Item>,
    ): Item {
        val id = target.ref.sdkTargetId()
        val dependencies =
            target.dependencies
                .filter { it.kind == "projectComponent" }
                .map { it.coordinate }
                .toSet() + id
        return Item(
            namespace = "game",
            selector = checkNotNull(target.gameTarget).target.targetId,
            kind = BuildHierarchyKind.GAME_TARGET,
            targetId = id,
        ).also { item ->
            item.uses +=
                operations.filter { it.targetId in dependencies && it.kind == BuildHierarchyKind.ASSEMBLY }.map(
                    Item::id,
                )
        }
    }

    private fun source(
        project: SdkPublishedProject,
        selector: String,
        relative: String?,
    ): Path? {
        val module = selector.substringBeforeLast(':').ifEmpty { ":" }
        val owner = project.modules[module]
        if (owner == null || relative == null) return null
        val path = Path.of(relative)
        require(
            !path.isAbsolute && path.normalize() == path,
        ) { "A pipeline source must be relative to its published module." }
        val file = owner.resolve(path)
        return file.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }?.toRealPath()?.also {
            require(it == file && it.startsWith(project.root)) { "A pipeline source is outside the published project." }
        }
    }

    private fun JsonNode?.orEmpty(): Iterable<JsonNode> = this ?: emptyList()

    private fun Iterable<JsonNode>.associatePublished(read: (JsonNode) -> Item): Map<String, Item> =
        buildMap {
            for (record in this@associatePublished) {
                val item = read(record)
                require(put(item.selector, item) == null) { "Duplicate Sarga registration: ${item.selector}." }
            }
        }

    private companion object {
        val YAML_SUFFIXES = setOf("yaml", "yml")
    }

    private class Item(
        private val namespace: String,
        val selector: String,
        var kind: BuildHierarchyKind,
        val targetId: String? = null,
        val source: Uri? = null,
        val sourceType: String? = null,
        val outputs: List<String> = emptyList(),
        val references: List<String> = emptyList(),
        val steps: Map<String, PipelineAuthoredTarget> = emptyMap(),
        val dependencies: Map<String, List<String>> = emptyMap(),
        val measurementInputs: List<String> = emptyList(),
    ) {
        val id = "$namespace:${targetId.takeIf { namespace == "game" } ?: selector}"
        val uses = linkedSetOf<String>()
        var placements: List<BuildHierarchyStage> = emptyList()
    }
}

private fun referenceSelector(
    selector: String,
    owner: String = ":",
): String {
    val operation = selector.substringBefore('@')
    return if (operation.startsWith(':')) operation else owner.substringBeforeLast(':') + ":" + operation
}
