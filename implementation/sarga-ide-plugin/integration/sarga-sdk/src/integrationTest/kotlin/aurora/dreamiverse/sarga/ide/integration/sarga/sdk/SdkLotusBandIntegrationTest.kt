package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class SdkLotusBandIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(NATIVE_TIMEOUT_SECONDS)
    fun publishesAndReopensTheApprovedLotusPlanArchiveBeforeLaunchingIt() {
        val project = copyLotusProject(root, "lotus-band")
        val target = target(project)
        SargaSdkAdapter().use { adapter ->
            val approved = buildRequest(target)
            assertTrue(value(adapter.check(approved)).isEmpty())
            val compile = adapter.build(approved)
            val output = complete(compile)
            val archive = checkNotNull(output.primary)
            assertEquals(approved, output.request)
            assertEquals(compile.id, archive.producer)
            assertEquals(listOf(archive), output.produced)
            assertRegisteredArchive(adapter, target, archive)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["jar", "splan"])
    @Timeout(NATIVE_TIMEOUT_SECONDS)
    fun compilesAndLaunchesTheDeclaredLotusBandOperation(format: String) {
        val project = copyLotusProject(root, "lotus-band")
        val target = target(project)
        SargaSdkAdapter().use { adapter ->
            val approvedBuild = buildRequest(target)
            assertTrue(value(adapter.check(approvedBuild)).isEmpty())
            val compile = adapter.build(approvedBuild)
            val output = complete(compile)
            val archive = checkNotNull(output.primary)
            assertEquals(approvedBuild, output.request)
            assertEquals(compile.id, archive.producer)
            assertEquals(listOf(archive), output.produced)
            assertRegisteredArchive(adapter, target, archive)

            val selected = if (format == "splan") savePlan(project, archive) else archive
            val request = localRequest(target, selected)
            val plan = value(adapter.resolve(request))
            assertEquals(selected, plan.resolvedBuild)
            val launched = adapter.launch(plan, request.grant)
            val finished = complete(launched)
            assertEquals(plan, finished.launch)
            assertEquals(OperationPhase.COMPLETED, finished.phase)
            assertEquals("local", finished.roles.single().role)
            assertTrue(finished.liveLogs.isEmpty())
            val stdout = finished.logs.single { Path.of(it.uri).fileName.toString() == "stdout.log" }
            assertEquals(launched.id, stdout.producer)
            val blend = publishedBand(project)
            assertTrue(Files.size(blend) > 0L)
            assertTrue(Files.readString(Path.of(stdout.uri)).contains(blend.toString()))
            assertFalse(Files.exists(Path.of(stdout.uri).resolveSibling("selected.$format")))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @Timeout(NATIVE_TIMEOUT_SECONDS)
    fun stopsTheExactLotusBandRunWhileBlenderIsActive(closeWorkspace: Boolean) {
        val project = copyLotusProject(root, "lotus-band")
        val target = target(project)
        SargaSdkAdapter().use { adapter ->
            val archive = checkNotNull(complete(adapter.build(buildRequest(target))).primary)
            val request = localRequest(target, archive)
            val plan = value(adapter.resolve(request))
            val retainedRuns = value(adapter.bind(target)).run
            val operation = adapter.launch(plan, request.grant)
            val started =
                operation.events().use { events ->
                    events.filter { it.stage == "process-started" }.findFirst().orElseThrow()
                }
            val run = checkNotNull(started.snapshot).roles.single()
            val sdk = ProcessHandle.of(run.processId.toLong()).orElseThrow()
            checkRuntimeCapabilities(adapter, run, request.grant)
            val blender =
                assertTimeoutPreemptively<ProcessHandle>(START_TIMEOUT) {
                    var match = sdk.descendants().use { it.filter(::isBlenderProcess).findFirst() }
                    while (match.isEmpty && sdk.isAlive) {
                        Thread.sleep(POLL_MILLIS)
                        match = sdk.descendants().use { it.filter(::isBlenderProcess).findFirst() }
                    }
                    match.orElseThrow()
                }

            val wrongRole = adapter.stop(run.copy(role = "unrelated")) as Result.Failure
            assertEquals("sdk.run-inactive", wrongRole.diagnostics.single().code)
            assertSdkRunUnknown(adapter.resumeInputs(run.copy(role = "unrelated")))
            if (closeWorkspace) {
                adapter.close(target.workspace)
            } else {
                assertEquals(Result.Success(Unit), adapter.stop(run))
            }
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            assertEquals(OperationPhase.CANCELLED, terminal.phase)
            val failure = terminal.terminal as Result.Failure
            assertEquals("sdk.cancelled", failure.diagnostics.single().code)
            assertTimeoutPreemptively(STOP_TIMEOUT) {
                while (blender.isAlive) Thread.sleep(POLL_MILLIS)
            }
            assertFalse(sdk.isAlive)
            Files.walk(project).use { paths ->
                assertTrue(paths.noneMatch { it.fileName.toString() == "final.blend" })
            }
            adapter.close(target.workspace)
            assertSdkRunUnknown(adapter.stop(run))
            assertSdkRunUnknown(adapter.resumeInputs(run))
            assertSdkRunUnknown(retainedRuns.resumeInputs(run))
        }
    }

    private fun assertRegisteredArchive(
        adapter: SargaSdkAdapter,
        target: TargetRef,
        archive: ArtefactRef,
    ) {
        ZipFile(Path.of(archive.uri).toFile()).use { jar ->
            assertNotNull(jar.getEntry("META-INF/sarga/plans/index.json"))
            assertTrue(jar.entries().asSequence().any { it.name.endsWith(".splan") })
        }
        val artefacts = value(adapter.bind(target)).artefacts
        val query = ArtefactQuery(target, "jar", archive.producer, null)
        assertEquals(archive, value(artefacts.browse(query)).items.single().ref)
        assertEquals(archive, value(artefacts.browse(query.copy(format = null, producer = null))).items.single().ref)
        assertTrue(value(artefacts.browse(query.copy(producer = "previous"))).items.isEmpty())
        assertTrue(value(artefacts.browse(query.copy(format = "splan"))).items.isEmpty())
        assertTrue(
            value(artefacts.browse(query.copy(target = target.copy(graphFingerprint = "older")))).items.isEmpty(),
        )
        assertEquals(archive, value(artefacts.open(archive)).ref)
    }

    private fun publishedBand(project: Path): Path =
        Files.walk(project.resolve("build/sarga/runs/band")).use { files ->
            files
                .filter {
                    it.fileName.toString() == "final.blend" &&
                        Files.isRegularFile(
                            it,
                        )
                }.findFirst()
                .orElseThrow()
        }

    private fun target(project: Path): TargetRef {
        val workspace = WorkspaceRef("lotus-band", project.toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":", "band", sdk, "lotus-band-graph", SourceDialect.KOTLIN)
    }

    private fun buildRequest(target: TargetRef) =
        BuildRequest(target, target.target, "component", "jvm", "any", null, "compile", grant(target, "compile"))

    private fun localRequest(
        target: TargetRef,
        archive: ArtefactRef,
    ) = LaunchRequest(
        target,
        archive,
        "local",
        target.target,
        null,
        null,
        emptyList(),
        emptyList(),
        false,
        grant(target, "run"),
    )

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> complete(operation: Operation<T>): T {
        val last = operation.events().use { it.toList().last() }
        val output = value(checkNotNull(last.terminal))
        assertEquals(OperationPhase.COMPLETED, last.phase)
        return output
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val NATIVE_TIMEOUT_SECONDS = 120L
        val START_TIMEOUT: Duration = Duration.ofSeconds(30)
        val STOP_TIMEOUT: Duration = Duration.ofSeconds(8)
        const val POLL_MILLIS = 30L

        fun isBlenderProcess(process: ProcessHandle): Boolean {
            val command = process.info().command().orElse("")
            val name = Path.of(command).fileName.toString()
            return name.equals("blender", ignoreCase = true) || name.equals("blender.exe", ignoreCase = true)
        }
    }
}

private fun savePlan(
    project: Path,
    archive: ArtefactRef,
): ArtefactRef {
    val saved = project.resolve("band.splan")
    ZipFile(Path.of(archive.uri).toFile()).use { jar ->
        val entry = jar.entries().asSequence().single { it.name.endsWith(".splan") }
        jar.getInputStream(entry).use { Files.copy(it, saved) }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(saved))
    return archive.copy(uri = saved.toUri(), format = "splan", identity = HexFormat.of().formatHex(digest))
}

private fun checkRuntimeCapabilities(
    adapter: SargaSdkAdapter,
    run: RunRef,
    approval: ActionGrant,
) {
    val target = checkNotNull(run.build.target)
    for ((feature, result) in runtimeReplies(adapter, run, approval)) {
        assertSdkUnavailable(result, feature)
    }

    val unavailable = Path.of(target.workspace.root).resolve("missing-sdk")
    val missingTarget = target.copy(sdk = unavailable.toString())
    val missing = run.copy(build = run.build.copy(target = missingTarget))
    for ((_, result) in runtimeReplies(adapter, missing, approval)) {
        assertEquals("sdk.connection", (result as Result.Failure).diagnostics.single().code)
    }
    val unbound = run.copy(build = run.build.copy(target = null))
    assertSdkRunUnknown(adapter.detach(unbound))
}

private fun runtimeReplies(
    adapter: SargaSdkAdapter,
    run: RunRef,
    approval: ActionGrant,
): Map<String, Result<*>> {
    val attach = DebugRequest(run, null, run.build.identity, approval.copy(action = "debug.attach"))
    val session = DebugSessionRef(run, run.id)
    val pause = DebugCommand(run, "pause", null, null, null, null, session.sessionId)
    val query = InspectionQuery(run, null, null, setOf("lighting"), null)
    val capture = CaptureRequest(query, "screenshot", null, approval.copy(action = "inspection.capture"))
    return mapOf(
        "runtime debugging" to sdkTerminal(adapter.attach(attach)),
        "runtime debugger commands" to adapter.command(pause),
        "runtime debugger events" to sdkTerminal(adapter.observe(session)),
        "runtime debugger detach" to adapter.detach(run),
        "live runtime inspection" to adapter.inspect(query),
        "runtime captures" to sdkTerminal(adapter.capture(capture)),
        "native runtime inspector" to
            adapter.openNative(run, "frame debugger", approval.copy(action = "inspection.open-native")),
    )
}

private fun assertSdkRunUnknown(result: Result<*>) {
    assertEquals("sdk.run-unknown", (result as Result.Failure).diagnostics.single().code)
}
