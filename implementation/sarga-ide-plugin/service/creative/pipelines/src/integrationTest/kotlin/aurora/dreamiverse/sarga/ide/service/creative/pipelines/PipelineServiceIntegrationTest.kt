package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class PipelineServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun `discovers the acting preview and shows the declared animation handoff`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            writeIdentity(sdk, target)
            val actual = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"), "examples/blender/acting/pipelines/preview.yaml")
            val source = Files.createDirectory(root.resolve("pipelines")).resolve("preview.yaml")
            Files.copy(actual, source)
            register(":acting-preview")
            val service = PipelineService(success(sdk.bind(target)).pipelines)
            val query = PipelineQuery(target, "acting", null, grant(target, "pipeline.discover"))
            val entry = success(service.discover(query)).items.single()
            assertEquals(":acting-preview", entry.id)
            assertTrue(entry.runnable)
            assertEquals(entry, success(service.discover(query.copy(term = " acting "))).items.single())
            assertEquals(entry, success(service.list(target, null)).items.single())
            assertEquals(entry, success(service.discover(query.copy(term = " "))).items.single())
            val refused =
                service.discover(query.copy(grant = query.grant.copy(action = "pipeline.inspect"))) as Result.Failure
            assertEquals("pipeline.unapproved", refused.diagnostics.single().code)
            val expired = service.discover(query.copy(cursor = "expired-acting-catalogue")) as Result.Failure
            assertEquals("pipeline.cursor", expired.diagnostics.single().code)

            val ref = checkNotNull(entry.ref)
            val request = PipelineRequest(target, ref, null, emptyList(), null, grant(target, "pipeline.inspect"))
            val graph = success(service.graph(request))
            assertEquals(ref, graph.pipeline)
            assertFalse(graph.resolved)
            assertEquals(setOf("performance", "preview"), graph.nodes.map { it.id }.toSet())
            assertEquals(listOf(PipelineHandoff("performance", "animation", "preview", "animation", null)), graph.handoffs)
            assertEquals("sarga.blender.render-tool@1", graph.nodes.single { it.id == "preview" }.inputTypes["blender"])
            assertEquals("pipeline.authored-graph", graph.diagnostics.single().code)
            val known = success(service.graph(request.copy(graphRevision = graph.revision)))
            assertEquals(graph, known)
            val stale = service.graph(request.copy(graphRevision = "older-acting-preview")) as Result.Failure
            assertEquals("pipeline.graph-changed", stale.diagnostics.single().code)
            val unapproved = service.graph(request.copy(grant = null)) as Result.Failure
            assertEquals("pipeline.unapproved", unapproved.diagnostics.single().code)
            val anotherTarget = target.copy(graphFingerprint = "another-preview")
            val foreignPipeline = request.copy(pipeline = ref.copy(target = anotherTarget))
            val wrongSelection = service.graph(foreignPipeline) as Result.Failure
            assertEquals("pipeline.selection", wrongSelection.diagnostics.single().code)
            Files.delete(source)
            val deleted = service.graph(request) as Result.Failure
            assertEquals("pipeline.source", deleted.diagnostics.single().code)
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun `retains the installed SDK failure and the log for an approved whole pipeline invocation`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            writeIdentity(sdk, target)
            Files.writeString(Files.createDirectory(root.resolve("pipelines")).resolve("preview.yaml"),
                "schema_version: 1\npipeline: {id: example.review, version: 1}\n")
            register(":preview")
            val service = PipelineService(success(sdk.bind(target)).pipelines)
            val query = PipelineQuery(target, null, null, grant(target, "pipeline.discover"))
            val entry = success(service.discover(query)).items.single()
            val request = PipelineRequest(target, checkNotNull(entry.ref), null, emptyList(), null,
                grant(target, "pipeline.run"), entry)
            val other = target.copy(graphFingerprint = "another-preview")
            val reviewedStage = request.copy(stageId = "preview", grant = grant(target, "pipeline.stage"))
            val invalidSelections =
                listOf(
                    request.copy(pipeline = request.pipeline.copy(target = other)),
                    request.copy(pipeline = request.pipeline.copy(identity = "")),
                    request.copy(graphRevision = " "),
                    request.copy(inputs = listOf(request.pipeline.copy(target = other))),
                    request.copy(inputs = listOf(request.pipeline.copy(identity = ""))),
                    reviewedStage.copy(profile = " "),
                    reviewedStage.copy(inputBindings = mapOf("" to request.pipeline)),
                    reviewedStage.copy(stageId = " "),
                )
            for (selection in invalidSelections) {
                val denied = service.run(selection).events().use { it.toList().single().terminal } as Result.Failure
                assertEquals("pipeline.selection", denied.diagnostics.single().code)
            }
            val approval = checkNotNull(request.grant)
            val unreviewedGrants =
                listOf(
                    approval.copy(trusted = false),
                    approval.copy(action = "pipeline.stage"),
                    approval.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1)),
                    approval.copy(selectionFingerprint = " "),
                    approval.copy(selectionFingerprint = other.graphFingerprint),
                    approval.copy(confirmation = " "),
                )
            for (unreviewed in unreviewedGrants) {
                val refused = service.run(request.copy(grant = unreviewed))
                assertEquals(Result.Success(Unit), refused.cancel())
                val denied = refused.events().use { it.toList().single().terminal } as Result.Failure
                assertEquals("pipeline.unapproved", denied.diagnostics.single().code)
            }
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
            val operation = service.run(request)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            assertEquals(OperationPhase.FAILED, terminal.phase)
            val failure = terminal.terminal as Result.Failure
            assertEquals("sdk.command", failure.diagnostics.single().code)
            val snapshot = checkNotNull(terminal.snapshot)
            assertNull(snapshot.graph)
            assertTrue(snapshot.states.isEmpty())
            val receipt = snapshot.evidence.single()
            assertEquals(operation.id, receipt.producer)
            assertEquals(target, receipt.target)
            assertTrue(Files.readString(Path.of(receipt.uri)).contains("sarga.project.json"))

            register(":updated")
            val stale = service.run(request)
            val changed = stale.events().use { it.toList().last().terminal } as Result.Failure
            assertEquals("pipeline.registration-changed", changed.diagnostics.single().code)
        }
    }

    @Test
    fun publishesReviewedCourseDescriptorReceipt() {
        val target = target().copy(target = "course")
        SargaSdkAdapter().use { sdk ->
            writeIdentity(sdk, target)
            writeCoursePipeline()
            compileCoursePlan(target.sdk)
            val providers = success(sdk.bind(target))
            val service = PipelineService(providers.pipelines)
            val entry =
                success(service.discover(PipelineQuery(target, "course", null, grant(target, "pipeline.discover"))))
                    .items
                    .single()
            val request =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.inspect"),
                    entry,
                )
            val graph = success(service.graph(request))
            assertTrue(graph.resolved)
            assertFalse(graph.inputRevision.isNullOrBlank())
            assertEquals(
                PipelineHandoff("descriptor", "project", "map", "project", "sarga.artifact.uri"),
                graph.handoffs.single(),
            )
            val input =
                checkNotNull(
                    graph.nodes.single { it.id == "map" }.sdkStage,
                ).inputs.single { it.id == "project" }
            assertEquals(1, input.version)
            assertEquals("descriptor", input.producer?.identity)
            val stage =
                request.copy(
                    stageId = "descriptor",
                    graphRevision = graph.revision,
                    grant = grant(target, "pipeline.stage"),
                )
            rejectUnreviewedRuns(service, stage)

            val operation = service.run(stage)
            val events = operation.events().use { it.toList() }
            assertTrue(events.any { it.stage == "descriptor" && it.phase == OperationPhase.RUNNING })
            val complete = success(checkNotNull(events.last().terminal))
            assertEquals(mapOf("descriptor" to OperationPhase.COMPLETED), complete.states)
            val receipt = complete.stageReceipts.getValue("descriptor").single()
            assertEquals(receipt, complete.evidence.single())
            assertEquals(operation.id, receipt.producer)
            val view = success(providers.artefacts.open(receipt))
            assertEquals(graph.revision, view.metadata["workflowGraphRevision"])
            assertEquals("project", view.metadata["workflowOutputId"])
            assertTrue(Files.readString(Path.of(receipt.uri)).contains("EngineAssociation"))
        }
    }

    private fun rejectUnreviewedRuns(
        service: PipelineService,
        stage: PipelineRequest,
    ) {
        val stale = service.run(stage.copy(graphRevision = "stale")).events().use { it.toList().last() }
        assertEquals(
            listOf("pipeline.graph-changed"),
            (stale.terminal as Result.Failure).diagnostics.map { it.code },
        )
        val missing = service.run(stage.copy(stageId = "map")).events().use { it.toList().last() }
        assertEquals(listOf("pipeline.inputs"), (missing.terminal as Result.Failure).diagnostics.map { it.code })
    }

    private fun writeCoursePipeline() {
        Files.writeString(
            root.resolve("sarga.project.json"),
            """{
              "schemaVersion":1,"projects":[{"projectPath":":","directory":""}],
              "targets":[{"id":":course","kind":"MODEL","providerClass":"example.CoursePlan",
                "sourceRoots":[{"id":"course","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]}]
            }""",
        )
        Files.writeString(
            root.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":course","source":"course.yaml","resultsRoot":"build/results",
              "catalogues":[{"capabilityId":"sarga.unreal","id":"sarga.unreal.game","version":1}]}]}""",
        )
        for (resource in listOf(
            "Course.sarga" to "src/main/sarga/example/Course.sarga",
            "course.yaml" to "course.yaml",
        )) {
            val file = root.resolve(resource.second)
            Files.createDirectories(file.parent)
            checkNotNull(javaClass.getResourceAsStream("/resolved-pipeline/${resource.first}")).use {
                Files.copy(it, file)
            }
        }
    }

    private fun compileCoursePlan(sdk: String) {
        val log = root.resolve("compile.log")
        val process =
            ProcessBuilder(sdk, "compile", "src/main/sarga", "--output", "build/plans")
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            check(
                process.waitFor(COURSE_COMPILE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS) &&
                    process.exitValue() == 0,
            ) {
                Files.readString(log)
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun register(id: String) {
        Files.writeString(
            root.resolve("sarga.run.json"),
            """{"pipelines":[{"id":"$id","source":"pipelines/preview.yaml"}]}""",
        )
    }

    private fun target(): TargetRef =
        TargetRef(
            WorkspaceRef("pipeline", root.toUri(), 1),
            ":",
            "main",
            System.getenv("SARGA_SDK_EXECUTABLE"),
            "project-revision",
            SourceDialect.KOTLIN,
        )

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun writeIdentity(
        sdk: SargaSdkAdapter,
        target: TargetRef,
    ) {
        val request =
            ScaffoldRequest(
                target.workspace,
                root.toUri(),
                "preview-studio",
                "project",
                target.sdk,
                target.dialect,
                "default",
                emptyList(),
                emptySet(),
                emptyList(),
                true,
            )
        val identity = success(sdk.prepareScaffold(request)).single { it.relativePath == "sarga.build.json" }
        Files.write(root.resolve(identity.relativePath), identity.content.toByteArray())
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val COURSE_COMPILE_TIMEOUT_SECONDS = 90L
