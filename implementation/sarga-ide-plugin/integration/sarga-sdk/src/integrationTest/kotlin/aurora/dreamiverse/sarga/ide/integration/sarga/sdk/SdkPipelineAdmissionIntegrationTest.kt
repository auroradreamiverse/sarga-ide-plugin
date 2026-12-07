package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class SdkPipelineAdmissionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsPipelineApprovalsScopedToTheirActionAndWorkspaceRevision() {
        val target = previewTarget().copy(sdk = authoredConverter(root).toString())
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val inspect = request(pipelines, target)
            assertTrue(value(pipelines.graph(inspect)).nodes.isNotEmpty())

            val discovery = PipelineQuery(target, ":acting-preview", null, checkNotNull(inspect.grant))
            assertFailure("pipeline.unapproved", pipelines.discover(discovery))
            val runWithInspectionGrant = pipelines.run(inspect)
            assertRejected("pipeline.unapproved", runWithInspectionGrant)

            val reopened = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            val staleProvider =
                inspect.copy(
                    target = reopened,
                    pipeline = inspect.pipeline.copy(target = reopened),
                    grant = grant(reopened, "pipeline.inspect"),
                )
            assertFailure("pipeline.unapproved", pipelines.graph(staleProvider))

            val unsigned = target.copy(graphFingerprint = " ")
            val missingRevision = PipelineQuery(unsigned, ":acting-preview", null, grant(unsigned, "pipeline.discover"))
            assertFailure("pipeline.unapproved", pipelines.discover(missingRevision))
            assertFalse(Files.exists(Path.of(target.workspace.root).resolve("build/sarga/ide")))
        }
    }

    @Test
    fun refusesOtherPipelineSourcesAndRegistrationsBeforeNativeExecution() {
        val target = previewTarget().copy(sdk = authoredConverter(root).toString())
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val inspect = request(pipelines, target)
            val ref = inspect.pipeline
            val otherTarget = ref.copy(target = target.copy(target = "performance"))
            val external = ref.copy(uri = URI.create("urn:sarga:acting-preview"))
            val relative = ref.copy(uri = URI.create("file:relative-preview.yaml"))
            for (offered in listOf(otherTarget, external, relative)) {
                assertFailure("pipeline.source", pipelines.graph(inspect.copy(pipeline = offered)))
            }

            val run = inspect.copy(grant = grant(target, "pipeline.run"))
            val registration = checkNotNull(run.registration)
            val invalid =
                listOf(
                    registration.copy(runnable = false),
                    registration.copy(ref = null),
                    registration.copy(id = "acting-preview"),
                )
            for (selection in invalid) {
                assertRejected("pipeline.registration", pipelines.run(run.copy(registration = selection)))
            }
            assertRejected("sdk.unsupported", pipelines.run(run.copy(inputs = listOf(ref))))
            assertFalse(Files.exists(Path.of(target.workspace.root).resolve("build/sarga/ide")))
        }
    }

    @Test
    fun requiresAnExactWorkspaceGraphAndSupportedOptionsBeforeRunningARegisteredPipeline() {
        val target = previewTarget().copy(sdk = authoredConverter(root).toString())
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val inspection = request(pipelines, target)
            val reopened = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            assertFailure("sdk.workspace", pipelines.list(reopened, null))

            val run = inspection.copy(grant = grant(target, "pipeline.run"))
            assertRejected("pipeline.graph-required", pipelines.run(run.copy(graphRevision = "old-reviewed-graph")))
            assertRejected("sdk.unsupported", pipelines.run(run.copy(profile = "production")))
            assertRejected(
                "sdk.unsupported",
                pipelines.run(
                    run.copy(
                        inputBindings =
                            mapOf("linked-scene" to run.pipeline),
                    ),
                ),
            )
            val stage = run.copy(stageId = "preview/review", grant = grant(target, "pipeline.stage"))
            assertRejected("sdk.unsupported", pipelines.run(stage))
            assertFalse(Files.exists(Path.of(target.workspace.root).resolve("build/sarga/ide")))
        }
    }

    @Test
    fun refusesAReviewedPipelineWhenItsSavedSourceOrRegistrationChanges() {
        val target = previewTarget().copy(sdk = authoredConverter(root).toString())
        val workspace = Path.of(target.workspace.root)
        val declaration = workspace.resolve("sarga.run.json")
        val source = workspace.resolve("preview.yaml")
        val savedRegistration = Files.readString(declaration)
        val savedSource = Files.readString(source)
        SargaSdkAdapter().use { adapter ->
            val access = value(adapter.bind(target)).pipelines
            val inspection = request(access, target)
            val run = inspection.copy(grant = grant(target, "pipeline.run"))
            val graph = value(access.graph(inspection))

            Files.writeString(source, "$savedSource\n# Changed after review\n")
            assertFailure("pipeline.source", access.graph(inspection))
            assertRejected("pipeline.registration-changed", access.run(run))

            Files.writeString(source, savedSource)
            assertEquals(graph, value(access.graph(inspection)))
            Files.writeString(declaration, """{"pipelines":[]}""")
            assertRejected("pipeline.registration-changed", access.run(run))

            Files.writeString(declaration, savedRegistration)
            assertTrue(value(access.graph(inspection)).nodes.isNotEmpty())
            assertFalse(Files.exists(workspace.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun keepsNativeDiagnosticsAndRejectsUnsupportedAuthoredFormatsDuringInspection() {
        val target = previewTarget().copy(sdk = authoredConverter(root).toString())
        val workspace = Path.of(target.workspace.root)
        SargaSdkAdapter().use { adapter ->
            val access = value(adapter.bind(target)).pipelines
            val original = request(access, target)
            val unsupported = original.pipeline.copy(format = "mp4")
            assertFailure("sdk.unsupported", access.graph(original.copy(pipeline = unsupported)))

            val malformed = workspace.resolve("malformed.yaml")
            Files.writeString(malformed, "pipeline: [invalid")
            val selected = original.pipeline.copy(uri = malformed.toUri(), identity = artefactDigest(malformed))
            val failure = access.graph(original.copy(pipeline = selected)) as Result.Failure
            assertEquals("sdk.command", failure.diagnostics.single().code)
            assertTrue(
                failure.diagnostics
                    .single()
                    .message
                    .contains("pipeline", ignoreCase = true),
            )
            assertFalse(Files.exists(workspace.resolve("build/sarga/ide")))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LEGACY_SDK_EXECUTABLE", matches = ".+")
    fun usesTheCommandsAdvertisedByTheSelectedLegacySdk() {
        val current = previewTarget()
        val legacy = current.copy(sdk = checkNotNull(System.getenv("SARGA_LEGACY_SDK_EXECUTABLE")))
        SargaSdkAdapter().use { adapter ->
            val request = request(value(adapter.bind(current)).pipelines, current)
            val providers = value(adapter.bind(legacy))
            val capabilities = value(providers.project.capabilities(legacy)).available
            assertTrue("pipeline convert" in capabilities && "pipeline run" in capabilities)
            assertFalse("convert" in capabilities || "run pipeline" in capabilities || "docs" in capabilities)
            assertEquals("local", value(adapter.destinations(legacy)).single().id)
            val inspect =
                request.copy(
                    target = legacy,
                    pipeline = request.pipeline.copy(target = legacy),
                    grant = grant(legacy, "pipeline.inspect"),
                )
            val graph = (providers.pipelines.graph(inspect) as Result.Failure).diagnostics.single()
            assertEquals("sdk.unsupported", graph.code)
            assertTrue(graph.message.contains("pipeline conversion"), graph.message)

            val run =
                inspect.copy(
                    registration = checkNotNull(inspect.registration).copy(ref = inspect.pipeline),
                    grant = grant(legacy, "pipeline.run"),
                )
            val operation = providers.pipelines.run(run)
            val terminal = operation.events().use { it.toList().last() }
            val execution = (terminal.terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.unsupported", execution.code)
            assertTrue(execution.message.contains("pipeline search"), execution.message)

            assertFalse(Files.exists(Path.of(legacy.workspace.root).resolve("build/sarga/ide")))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun reportsAnInterruptedCliPipelineAsCancelledAndRetainsItsReceipt() {
        val target = previewTarget().copy(sdk = authoredConverter(root).toString())
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val run = request(pipelines, target).copy(grant = grant(target, "pipeline.run"))
            val registration = checkNotNull(run.registration)
            val operation = pipelines.run(run)
            val native = awaitNativePipeline(Path.of(target.workspace.root), registration.id)
            val signal = ProcessBuilder("/bin/kill", "-INT", native.pid().toString()).start()
            assertEquals(0, signal.waitFor())
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            assertEquals(OperationPhase.CANCELLED, terminal.phase, terminal.terminal.toString())
            assertFailure("sdk.cancelled", checkNotNull(terminal.terminal))
            val log = events.flatMap { it.outputs }.single()
            assertEquals(operation.id, log.producer)
            assertEquals(target, log.target)
            assertTrue(Files.isRegularFile(Path.of(log.uri)))
            assertFalse(native.isAlive)
        }
    }

    private fun awaitNativePipeline(
        project: Path,
        id: String,
    ): ProcessHandle =
        assertTimeoutPreemptively<ProcessHandle>(NATIVE_START_TIMEOUT) {
            val arguments = arrayOf("-C", project.toString(), "run", "-pipeline", id)

            fun find(): ProcessHandle? =
                ProcessHandle.current().children().use { children ->
                    val processes = children.iterator().asSequence()
                    processes.firstOrNull { child ->
                        val actual = child.info().arguments().orElse(emptyArray())
                        actual.contentEquals(arguments)
                    }
                }

            var native = find()
            while (native == null) {
                Thread.sleep(NATIVE_POLL_MILLIS)
                native = find()
            }
            native
        }

    private fun previewTarget(): TargetRef {
        val project = InstalledSdkProject(root)
        val installed = project.initialize()
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        Files.copy(
            reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
            project.root.resolve("preview.yaml"),
        )
        Files.writeString(
            project.root.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"preview.yaml"}]}""",
        )
        return installed.copy(target = "acting-preview")
    }

    private fun request(
        pipelines: SdkPipelineAccess,
        target: TargetRef,
    ): PipelineRequest {
        val discovery = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
        val entry = value(pipelines.discover(discovery)).items.single()
        return PipelineRequest(
            target,
            checkNotNull(entry.ref),
            null,
            emptyList(),
            null,
            grant(target, "pipeline.inspect"),
            entry,
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertRejected(
        code: String,
        operation: Operation<*>,
    ) {
        val events = operation.events().use { it.toList() }
        val terminal = events.last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertFailure(code, checkNotNull(terminal.terminal))
        assertTrue(events.all { it.outputs.isEmpty() })
    }

    private fun assertFailure(
        code: String,
        result: Result<*>,
    ) {
        assertEquals(code, (result as Result.Failure).diagnostics.single().code)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        val NATIVE_START_TIMEOUT: Duration = Duration.ofSeconds(10)
        const val NATIVE_POLL_MILLIS = 5L
    }
}
