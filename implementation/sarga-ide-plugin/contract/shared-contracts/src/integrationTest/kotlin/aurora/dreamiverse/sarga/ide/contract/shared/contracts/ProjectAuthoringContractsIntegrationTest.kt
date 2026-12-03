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
        val sourceChange = FileChange(destination.resolve(starter.relativePath).toUri(), null, starter.content)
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
    }

    @Test
    fun keepsTaskOutputsAndDependenciesWithTheImportedTarget() {
        val source = authoringSource("val preview = true\n")
        val target = source.target
        val sourceRoot = root.resolve("src/main/sarga").toUri()
        val dependency = DependencyView("studio:review-assets:1.0", "library", sourceRoot, null)
        val outputRoot = root.resolve("build/preview").toUri()
        val model =
            TargetModel(
                target,
                listOf(sourceRoot),
                listOf(outputRoot),
                listOf(dependency),
                listOf("preview"),
                CapabilitySet(setOf("authoring"), emptyMap(), target.graphFingerprint),
            )
        val snapshot = ProjectSnapshot(target.workspace, target.dialect, listOf(model), target, emptyList())
        val grant = ActionGrant(target.workspace, "task.run", true, target.graphFingerprint, "check-preview")
        val task = GradleTaskRequest(target, ":preview:check", listOf("--offline"), grant)
        val imported = GradleBuildModel(snapshot, listOf(task.taskPath), listOf(outputRoot))
        val build = imported.copy(outputsByTask = mapOf(task.taskPath to model.outputs))

        assertTrue(imported.outputsByTask.isEmpty())
        assertNull(dependency.scope)
        assertEquals(target.dialect, build.project.active?.dialect)
        assertEquals(model.outputs, build.outputsByTask[task.taskPath])
        assertEquals(
            "studio:review-assets:1.0",
            build.project.targets
                .single()
                .dependencies
                .single()
                .coordinate,
        )
    }

    @Test
    fun carriesTheSameDocumentRevisionThroughCompletionAndNavigation() {
        val source = authoringSource("val review = pipeline(\"review\", 1) {\n    inp\n}\n")
        val start = source.text.indexOf("inp")
        val selection = Range(start, start + "inp".length)
        val span = SourceSpan(source.uri, source.version, selection)
        val query = SourceQuery(source, "complete", selection.end, selection, "inp", null)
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
    }

    @Test
    fun keepsTheDocsAndRunnableExampleOnTheSelectedSdkRevision() {
        val source = authoringSource("val scene = input(\"scene\")\n")
        val target = source.target
        val catalogue = catalogueFor(target)
        val start = source.text.indexOf("input")
        val span = SourceSpan(source.uri, source.version, Range(start, start + "input".length))
        val request = DocQuery(target, "pipeline.input", null, null)
        val example = ExampleRef("review.scene", target, span, catalogue.dialect, "scene", emptyList())
        val doc =
            DocumentationEntry(
                request.reference!!,
                "Scene binding",
                "input(id: String)",
                "Declare a binding.",
                span,
                listOf(example),
            )
        val page = Page(listOf(doc), null, catalogue.sourceRevision)
        val viewRequest = DocumentationViewRequest(request.target, root.toUri())
        val view =
            DocumentationView("review-docs", viewRequest.target, root.resolve("docs/index.html").toUri(), page.revision)

        assertEquals(
            source.uri,
            page.items
                .single()
                .examples
                .single()
                .source.uri,
        )
        assertEquals(catalogue.dialect, view.target.dialect)
        assertEquals(catalogue.sourceRevision, view.sdkRevision)
        assertEquals(
            view.target,
            page.items
                .single()
                .examples
                .single()
                .target,
        )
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
