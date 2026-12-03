package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class ProjectAuthoringContractsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsExistingGradleContentAndDialectInTheScaffoldPlan() {
        val settings = Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"Review\"\n")
        val workspace = WorkspaceRef("review", root.toUri(), 1L)
        val request =
            ScaffoldRequest(
                workspace = workspace,
                parent = root.toUri(),
                name = "preview",
                kind = "animation",
                sdk = "sarga",
                dialect = SourceDialect.KOTLIN,
                starter = "scene-review",
                modules = listOf("preview"),
                capabilities = setOf("authoring", "render"),
                targets = listOf("desktop"),
                wrapper = false,
            )
        val source = "val review = true\n"
        val starter = StarterFile("src/main/sarga/Review.sarga", Bytes(source.toByteArray()), executable = false)
        val destination = root.resolve(request.name)
        val previousSettings = Files.readAllBytes(settings)
        val updatedSettings = previousSettings.decodeToString() + "include(\":preview\")\n"
        val settingsChange = FileChange(settings.toUri(), hash(previousSettings), Bytes(updatedSettings.toByteArray()))
        val sourceChange =
            FileChange(destination.resolve(starter.relativePath).toUri(), null, starter.content, starter.executable)
        val plan =
            ScaffoldPlan(
                request.workspace,
                destination.toUri(),
                "preview-plan-1",
                listOf(settingsChange, sourceChange),
                emptyList(),
            )
        val grant = ActionGrant(workspace, "scaffold.create", true, plan.fingerprint, "create-preview")

        assertEquals(plan.fingerprint, grant.selectionFingerprint)
        assertEquals(hash(Files.readAllBytes(settings)), plan.changes.first().before)
        assertEquals(
            updatedSettings,
            plan.changes
                .first()
                .after
                .toByteArray()
                .decodeToString(),
        )
        assertEquals(
            source,
            plan.changes
                .last()
                .after
                .toByteArray()
                .decodeToString(),
        )
        assertNull(plan.changes.last().before)
        assertEquals(destination.resolve(starter.relativePath).toUri(), plan.changes.last().path)
        assertEquals(SourceDialect.KOTLIN, request.dialect)
        assertEquals("scene-review", request.starter)
        assertTrue(!request.wrapper && plan.changes.none(FileChange::executable))
        assertEquals("sha256", checkNotNull(plan.changes.first().before).algorithm)
    }

    @Test
    fun keepsTaskOutputsAndDependenciesWithTheImportedTarget() {
        val source = authoringSource("val preview = true\n")
        val target = source.target
        val sourceRoot = root.resolve("src/main/sarga").toUri()
        val binary = ArtefactRef(root.resolve("review-assets.jar").toUri(), "jar", "assets-v1", target, "gradle", null)
        val dependency = DependencyView("studio:review-assets:1.0", "library", sourceRoot, binary)
        val outputRoot = root.resolve("build/preview").toUri()
        val model =
            TargetModel(
                target,
                listOf(sourceRoot),
                listOf(outputRoot),
                listOf(dependency),
                listOf("preview"),
                CapabilitySet(setOf("authoring"), emptyMap(), target.graphFingerprint),
                kind = "model",
                resourceOnly = false,
            )
        val snapshot = ProjectSnapshot(target.workspace, target.dialect, listOf(model), target, emptyList())
        val grant = ActionGrant(target.workspace, "task.run", true, target.graphFingerprint, "check-preview")
        val task = GradleTaskRequest(target, ":preview:check", listOf("--offline"), grant)
        val imported = GradleBuildModel(snapshot, listOf(task.taskPath), listOf(outputRoot))
        val build = imported.copy(outputsByTask = mapOf(task.taskPath to model.outputs))
        val preview =
            BuildRequest(
                target,
                "preview",
                "client",
                "macos",
                "arm64",
                "preview",
                "build",
                ActionGrant(target.workspace, "build", true, target.graphFingerprint, "build-preview"),
            )
        val queued = task.copy(build = preview)

        assertTrue(imported.outputsByTask.isEmpty())
        assertEquals(listOf("--offline"), queued.arguments)
        assertEquals(target.workspace, queued.grant.workspace)
        assertEquals(target, queued.target)
        assertEquals(queued.target, queued.build?.target)
        verifyImportedTarget(build, queued.taskPath, model)
    }

    private fun verifyImportedTarget(
        build: GradleBuildModel,
        taskPath: String,
        expected: TargetModel,
    ) {
        val imported = build.project.targets.single()
        assertEquals(expected.ref, build.project.active)
        assertEquals("model", imported.kind)
        assertEquals(false, imported.resourceOnly)
        assertEquals(expected.sources, imported.sources)
        assertEquals(listOf("preview"), imported.profileIds)
        assertTrue("authoring" in imported.capabilities.available)
        assertTrue(imported.buildActions.isEmpty() && imported.buildActionDiagnostics.isEmpty())
        assertEquals(listOf(taskPath), build.taskPaths)
        assertEquals(build.outputRoots, build.outputsByTask[taskPath])
        val dependency = imported.dependencies.single()
        assertEquals("studio:review-assets:1.0", dependency.coordinate)
        assertEquals("library", dependency.kind)
        assertEquals(imported.sources.single(), dependency.sources)
        assertEquals("assets-v1", dependency.binary?.identity)
        assertNull(dependency.scope)
    }

    @Test
    fun carriesTheSameDocumentRevisionThroughCompletionAndNavigation() {
        val source = authoringSource("val review = pipeline(\"review\", 1) {\n    inp\n}\n")
        val start = source.text.indexOf("inp")
        val selection = Range(start, start + "inp".length)
        val span = SourceSpan(source.uri, source.version, selection)
        val peer = source.copy(uri = source.uri.resolve("Scene.sarga"), text = "val scene = \"studio\"\n")
        val singleDocument = SourceQuery(source, "complete", selection.end, selection, "inp", null)
        assertTrue(singleDocument.relatedDocuments.isEmpty())
        val query = singleDocument.copy(relatedDocuments = listOf(peer))
        val catalogue = catalogueFor(source.target)
        val entry = "input(\"scene\")"
        val item =
            CompletionItem(
                "pipeline.input",
                "input",
                "input(id: String)",
                entry,
                emptyList(),
                listOf(Range(7, 12)),
                "Declare the scene binding.",
                SourceEdit(span, entry),
            )
        val context =
            SemanticContext(
                query.source,
                query.offset!!,
                "PipelineDocumentBuilder",
                "SourceBinding",
                listOf(item),
                setOf("pipeline.input"),
                catalogue.moduleFingerprints,
            )
        val completion = CompletionResult(context, listOf(item), emptyList())
        val symbol = SourceMatch("input", "function", span, item.signature)
        val analysis =
            AnalysisResult(source, completion.diagnostics, listOf(symbol), emptyList(), listOf(symbol), emptyList())
        val edit = completion.items.single().edit!!
        val applied = source.text.replaceRange(edit.span.range.start, edit.span.range.end, edit.replacement)

        assertTrue("    input(\"scene\")" in applied)
        assertEquals(
            source.version,
            analysis.outline
                .single()
                .source.revision,
        )
        assertEquals(source.version, edit.span.revision)
        assertEquals(catalogue.moduleFingerprints, completion.context.moduleFingerprints)
        assertTrue(item.id in completion.context.accessibleExports)
        verifyCompletionContext(query, completion, catalogue)
        assertEquals("function", analysis.outline.single().kind)
        assertEquals(item.signature, analysis.outline.single().detail)
        assertNull(edit.span.contentDigest)
    }

    private fun verifyCompletionContext(
        query: SourceQuery,
        completion: CompletionResult,
        catalogue: CatalogueRef,
    ) {
        val context = completion.context
        assertEquals("complete", query.action)
        assertNull(query.cursor)
        val selection = checkNotNull(query.selection)
        assertEquals(query.text, query.source.text.substring(selection.start, selection.end))
        assertEquals(query.source.target, query.relatedDocuments.single().target)
        assertEquals(query.source, context.source)
        assertEquals(selection.end, context.offset)
        assertEquals("PipelineDocumentBuilder", context.receiver)
        assertEquals("SourceBinding", context.expectedType)
        assertTrue(!context.incomplete)
        assertEquals(completion.items, context.symbols)
        assertEquals(query.source.target.dialect, catalogue.dialect)
        assertEquals("catalogue-kotlin.json", Path.of(catalogue.uri).fileName.toString())
        assertEquals("2", catalogue.schema)
        assertEquals("catalogue-v1", catalogue.fingerprint)
        assertEquals("sdk-source-v1", catalogue.sourceRevision)
        val item = completion.items.single()
        assertTrue(item.label.startsWith(checkNotNull(query.text)))
        val placeholder = item.placeholders.single()
        assertEquals("scene", item.insertion.substring(placeholder.start, placeholder.end))
        assertEquals(item.insertion, item.edit?.replacement)
        assertTrue(item.imports.isEmpty() && item.additionalEdits.isEmpty())
        assertEquals("Declare the scene binding.", item.doc)
        val editPlan = EditPlan(query.source.target, listOf(checkNotNull(item.edit)), completion.diagnostics)
        assertEquals(query.source.target, editPlan.target)
        assertTrue(editPlan.diagnostics.isEmpty())
    }

    private fun authoringSource(text: String): SourceSnapshot {
        val path = Files.writeString(root.resolve("Review.sarga"), text)
        val workspace = WorkspaceRef("review", root.toUri(), 1L)
        val target = TargetRef(workspace, ":preview", "review", "sarga", "graph-1", SourceDialect.KOTLIN)
        val documentRevision = 3L
        return SourceSnapshot(target, path.toUri(), documentRevision, Files.readString(path))
    }

    private fun catalogueFor(target: TargetRef): CatalogueRef =
        CatalogueRef(
            root.resolve("catalogue-kotlin.json").toUri(),
            "2",
            "catalogue-v1",
            "sdk-source-v1",
            target.dialect,
            mapOf(":orchestration.pipeline" to "pipeline-api-v1"),
        )

    private fun hash(bytes: ByteArray): FileHash =
        FileHash("sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
}
