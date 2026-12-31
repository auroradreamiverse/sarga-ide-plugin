package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class SdkPipelineIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(60)
    @EnabledIfEnvironmentVariable(named = "SARGA_PIPELINE_SCOPE_FIXTURE", matches = ".+")
    fun launchesThePublicLotusRingCommandFromADeclaredProjectWithoutAReviewedGraph() {
        val fixture = Path.of(checkNotNull(System.getenv("SARGA_PIPELINE_SCOPE_FIXTURE")))
        val project = root.resolve("Lotus Ring")
        check(fixture.resolve("kotlin").toFile().copyRecursively(project.toFile()))
        val yaml = project.resolve("src/main/pipelines/lotus-m1-ring.yaml")
        val invalid = Files.readString(yaml).replaceFirst("component: band", "component: [band")
        Files.writeString(yaml, invalid)
        val workspace = WorkspaceRef("lotus-ring", project.toRealPath().toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val target = TargetRef(workspace, ":", "studio-library", sdk, "lotus-ring-review", SourceDialect.KOTLIN)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val entry = value(pipelines.list(target, null)).items.single { it.id == ":lotus-m1-ring" }
            val source = checkNotNull(entry.ref)
            val request = PipelineRequest(target, source, null, emptyList(), null, grant(target, "pipeline.run"), entry)
            val first = pipelines.run(request)
            val second = pipelines.run(request)
            assertNotEquals(first.id, second.id)
            val logs =
                listOf(first, second).map { invocation ->
                    val events = invocation.events().use { it.toList() }
                    assertEquals(OperationPhase.FAILED, events.last().phase)
                    val launch = events.mapNotNull { it.snapshot?.launch }.distinct().single()
                    assertEquals(workspace.root, launch.workspaceRoot)
                    assertEquals(Path.of(sdk).toRealPath().toString(), launch.sdkHandle)
                    assertEquals(entry.id, launch.selector)
                    assertNull(launch.observation)
                    val failure = checkNotNull(events.last().terminal) as Result.Failure
                    assertEquals("sdk.command", failure.diagnostics.single().code)
                    val log = events.flatMap { it.outputs }.single()
                    val outcome = events.mapNotNull { it.snapshot?.outcome }.single()
                    assertEquals(1, outcome.exitCode)
                    assertEquals(log, outcome.log)
                    assertTrue(outcome.outputPaths.isEmpty())
                    assertEquals(invocation.id, log.producer)
                    assertEquals(log, failure.diagnostics.single().log)
                    val nativeOutput = Files.readString(Path.of(log.uri))
                    assertEquals(1, nativeOutput.lineSequence().count { "Pipeline :lotus-m1-ring  exit 1" in it })
                    assertTrue("while parsing a flow sequence" in nativeOutput)
                    log.uri
                }
            assertNotEquals(logs[0], logs[1])
            assertFalse(Files.exists(project.resolve("build/results/assets/lotus-ring.blend")))

            val reviewed = request.copy(stageId = "cup", grant = grant(target, "pipeline.stage"))
            assertEquals("pipeline.graph-required", failure(terminal(pipelines.run(reviewed))))
        }
    }

    @Test
    fun refusesDiscoveryAndGraphInspectionOutsideTheSelectedWorkspaceAndSource() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val source = copyActingPipelinePreview(project.root).toRealPath()
        val id = ":acting-preview"
        register(project.root, listOf(id))

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val other = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            assertEquals("sdk.workspace", failure(pipelines.list(other, null)))
            val otherQuery = PipelineQuery(other, id, null, grant(other, "pipeline.discover"))
            assertEquals("pipeline.unapproved", failure(pipelines.discover(otherQuery)))

            val entry =
                value(pipelines.discover(PipelineQuery(target, id, null, grant(target, "pipeline.discover"))))
                    .items
                    .single()
            val ref = checkNotNull(entry.ref)
            val request = PipelineRequest(target, ref, null, emptyList(), null, grant(target, "pipeline.inspect"))
            val outside = Files.copy(source, root.resolve("outside.yaml"))
            val rejectedSources =
                listOf(
                    ref.copy(target = other),
                    ref.copy(uri = URI.create("https://example.invalid/preview.yaml")),
                    ref.copy(uri = source.resolveSibling("missing.yaml").toUri()),
                    ref.copy(uri = outside.toUri()),
                    ref.copy(uri = source.parent.toUri()),
                )
            for (rejected in rejectedSources) {
                assertEquals(
                    "pipeline.source",
                    failure(pipelines.graph(request.copy(pipeline = rejected))),
                    "$rejected",
                )
            }
            val unsupported = request.copy(pipeline = ref.copy(format = "sarga.run.registration"))
            assertEquals("sdk.unsupported", failure(pipelines.graph(unsupported)))
            assertEquals(ref, value(pipelines.graph(request)).pipeline)
            assertEquals(ref.identity, artefactDigest(source))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun requiresAnExactReviewedRegistrationAndRejectsLegacyInvocationOptions() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        copyActingPipelinePreview(project.root)
        val id = ":acting-preview"
        register(project.root, listOf(id))

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, id, null, grant(target, "pipeline.discover"))
            val entry = value(pipelines.discover(query)).items.single()
            val ref = checkNotNull(entry.ref)
            val request = PipelineRequest(target, ref, null, emptyList(), null, grant(target, "pipeline.run"), entry)
            val unavailable =
                listOf(
                    entry.copy(runnable = false),
                    entry.copy(id = "acting-preview"),
                    entry.copy(ref = ref.copy(identity = "a".repeat(64))),
                )
            for (registration in unavailable) {
                assertEquals(
                    "pipeline.registration",
                    failure(terminal(pipelines.run(request.copy(registration = registration)))),
                )
            }
            val foreignGraph = request.copy(graphRevision = "previous-review")
            assertEquals("pipeline.graph-required", failure(terminal(pipelines.run(foreignGraph))))
            val options =
                listOf(
                    request.copy(inputs = listOf(ref)),
                    request.copy(inputBindings = mapOf("preview/inputs/animation" to ref)),
                )
            for (selected in options) {
                val operation = pipelines.run(selected)
                assertEquals("sdk.unsupported", failure(terminal(operation)))
                assertTrue(operation.events().use { events -> events.allMatch { it.outputs.isEmpty() } })
            }
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun pagesNativeRegistrationsAndRejectsACursorAfterEditingTheCatalogue() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val source = copyActingPipelinePreview(project.root)
        val ids = (1..REGISTRATION_COUNT).map { ":acting-preview-" + it.toString().padStart(2, '0') }
        register(project.root, ids)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, null, null, grant(target, "pipeline.discover"))
            val first = value(pipelines.list(target, null))
            assertEquals(first, value(pipelines.discover(query)))
            val cursor = checkNotNull(first.next)
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
            val last = value(pipelines.discover(query.copy(cursor = cursor)))
            assertEquals(ids, (first.items + last.items).map { it.id })
            assertEquals(ids.last(), last.items.single().id)
            assertEquals(first.revision, last.revision)
            assertNull(last.next)
            assertTrue(first.items.all { it.runnable && it.ref?.uri == source.toRealPath().toUri() })

            val other = target.copy(target = "preview-device", graphFingerprint = "device-graph")
            val retargeted = PipelineQuery(other, null, cursor, grant(other, "pipeline.discover"))
            assertEquals("pipeline.cursor", failure(pipelines.discover(retargeted)))
            val fresh = value(pipelines.discover(retargeted.copy(cursor = null)))
            assertEquals(first.items.map { it.id }, fresh.items.map { it.id })
            assertTrue(fresh.items.all { it.ref?.target == other })
            assertEquals(last, value(pipelines.discover(query.copy(term = " ", cursor = cursor))))

            val prefix = cursor.substringBefore(':')
            val invalid = query.copy(cursor = "$prefix:unavailable")
            assertEquals("pipeline.cursor", failure(pipelines.discover(invalid)))
            assertEquals("pipeline.cursor", failure(pipelines.discover(query.copy(cursor = "$prefix:1"))))
            val pastEnd = query.copy(cursor = "$prefix:$REGISTRATION_COUNT")
            assertEquals("pipeline.cursor", failure(pipelines.discover(pastEnd)))

            val search = query.copy(term = ids.last())
            assertEquals(last.items.single(), value(pipelines.discover(search)).items.single())
            assertEquals("pipeline.cursor", failure(pipelines.discover(search.copy(cursor = cursor))))
            register(project.root, ids.dropLast(1))
            assertEquals("pipeline.cursor", failure(pipelines.discover(query.copy(cursor = cursor))))
        }
    }

    @Test
    fun preservesTheNativeCatalogueDiagnosticAndRejectsAnUnavailableDeclaration() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        copyActingPipelinePreview(project.root)
        val id = ":acting-preview"
        register(project.root, listOf(id))

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, id, null, grant(target, "pipeline.discover"))
            val untrusted = query.copy(grant = query.grant.copy(trusted = false))
            assertEquals("pipeline.unapproved", failure(pipelines.discover(untrusted)))
            val entry = value(pipelines.discover(query)).items.single()
            val request =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.run"),
                    entry,
                )

            register(project.root, listOf(id, id))
            val catalogue = pipelines.discover(query) as Result.Failure
            assertEquals("sdk.command", catalogue.diagnostics.single().code)
            assertTrue(
                catalogue.diagnostics
                    .single()
                    .message
                    .contains("Duplicate project pipeline selector"),
            )
            assertEquals(catalogue, terminal(pipelines.run(request)))

            val declaration = project.root.resolve("sarga.run.json")
            Files.delete(declaration)
            Files.createDirectory(declaration)
            val invalidFile = (pipelines.discover(query) as Result.Failure).diagnostics.single()
            assertEquals("pipeline.catalogue", invalidFile.code)
            assertTrue(invalidFile.message.contains("Select a regular pipeline file"), invalidFile.message)
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun convertsTheAuthoredPreviewAndKeepsItsTypedHandoff() {
        val project = InstalledSdkProject(root)
        val target = project.initialize().copy(sdk = authoredConverter(root).toString())
        val source = copyActingPipelinePreview(project.root)
        register(project.root, listOf(":acting-preview"))

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, "acting-preview", null, grant(target, "pipeline.discover"))
            val entry = value(pipelines.discover(query)).items.single()
            val ref = checkNotNull(entry.ref)
            val request =
                PipelineRequest(target, ref, null, emptyList(), null, grant(target, "pipeline.inspect"), entry)
            val graph = value(pipelines.graph(request))

            assertEquals(ref, graph.pipeline)
            assertFalse(graph.resolved)
            assertEquals(listOf("performance", "preview"), graph.nodes.map { it.id })
            assertEquals(
                listOf(PipelineHandoff("performance", "animation", "preview", "animation", null)),
                graph.handoffs,
            )
            val preview = graph.nodes.single { it.id == "preview" }
            assertEquals("sarga.blender.render-tool@1", preview.inputTypes["blender"])
            val performance = graph.nodes.single { it.id == "performance" }
            assertEquals("sarga.blender.native-asset-bundle@1", performance.inputTypes["native-dependencies"])
            assertEquals("sarga.audio.native-clip-bundle@1", performance.inputTypes["audio"])
            assertTrue(performance.parameterTypes.isEmpty())
            assertEquals("pipeline.authored-graph", graph.diagnostics.single().code)
            assertEquals("pipeline.unapproved", failure(pipelines.graph(request.copy(grant = null))))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))

            Files.writeString(source, "\n# Updated preview description\n", APPEND)
            assertEquals("pipeline.source", failure(pipelines.graph(request)))

            val newerSchema = Files.readString(source).replace("schema_version: 1", "schema_version: 2")
            Files.writeString(source, newerSchema)
            val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source))
            val saved = request.copy(pipeline = ref.copy(identity = HexFormat.of().formatHex(digest)))
            val rejected = pipelines.graph(saved) as Result.Failure
            assertEquals("sdk.command", rejected.diagnostics.single().code)
            assertTrue(
                rejected.diagnostics
                    .single()
                    .message
                    .contains("Unsupported pipeline schema version"),
            )
        }
    }

    @Test
    fun acceptsTheExactRegisteredPipelineForCompileValidation() {
        val project = InstalledSdkProject(root)
        val target = project.initialize().copy(target = "acting-preview")
        copyActingPipelinePreview(project.root)
        register(project.root, listOf(":acting-preview"))

        SargaSdkAdapter().use { adapter ->
            val request =
                BuildRequest(
                    target,
                    target.target,
                    "pipeline",
                    "jvm",
                    "any",
                    null,
                    "compile",
                    grant(target, "compile"),
                )
            assertTrue(value(adapter.check(request)).isEmpty())

            val partial = target.copy(target = "acting")
            val approximate = request.copy(target = partial, variant = partial.target)
            assertEquals("sdk.compile-selection", failure(adapter.check(approximate)))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun keepsNativeFailureLogsAndRejectsAnEditedPipelineRegistration() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        copyActingPipelinePreview(project.root)
        register(project.root, listOf(":acting-preview"))

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, "acting-preview", null, grant(target, "pipeline.discover"))
            val entry = value(pipelines.discover(query)).items.single()
            val ref = checkNotNull(entry.ref)
            val approval = grant(target, "pipeline.run")
            val request = PipelineRequest(target, ref, null, emptyList(), null, approval, entry)
            assertEquals("pipeline.unapproved", failure(terminal(pipelines.run(request.copy(grant = null)))))
            assertEquals("pipeline.registration", failure(terminal(pipelines.run(request.copy(registration = null)))))
            assertEquals("sdk.unsupported", failure(terminal(pipelines.run(request.copy(profile = "studio")))))
            val stage = request.copy(stageId = "preview")
            assertEquals("pipeline.unapproved", failure(terminal(pipelines.run(stage))))
            val approvedStage = stage.copy(grant = grant(target, "pipeline.stage"))
            assertEquals("sdk.unsupported", failure(terminal(pipelines.run(approvedStage))))

            val operation = pipelines.run(request)
            val events = operation.events().use { it.toList() }
            assertEquals(OperationPhase.FAILED, events.last().phase)
            val error = (events.last().terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", error.code)
            val log = events.flatMap { it.outputs }.single()
            assertEquals(log, error.log)
            assertEquals(operation.id, log.producer)
            assertEquals(target, log.target)
            val nativeLog = Files.readString(Path.of(log.uri))
            assertTrue(nativeLog.contains("Pipeline :acting-preview  exit "))
            assertTrue(nativeLog.contains(error.message))

            val replacements = (1..REGISTRATION_COUNT).map { ":acting-preview-$it" }
            register(project.root, replacements)
            assertTrue(value(pipelines.discover(query)).next != null)
            val rejected = pipelines.run(request)
            assertEquals("pipeline.registration-changed", failure(terminal(rejected)))
            assertTrue(rejected.events().use { events -> events.allMatch { it.outputs.isEmpty() } })
        }
    }

    private fun register(
        project: Path,
        ids: List<String>,
    ) {
        val entries = ids.joinToString(",") { """{"id":"$it","source":"pipelines/preview.yaml"}""" }
        Files.writeString(project.resolve("sarga.run.json"), """{"pipelines":[$entries]}""")
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private companion object {
        const val REGISTRATION_COUNT = 26
    }
}
