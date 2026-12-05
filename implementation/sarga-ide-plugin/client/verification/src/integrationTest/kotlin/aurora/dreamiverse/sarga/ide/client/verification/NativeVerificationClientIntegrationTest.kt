package aurora.dreamiverse.sarga.ide.client.verification

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import aurora.dreamiverse.sarga.ide.service.verification.testing.TestingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeVerificationClientIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_DISTANCE_TEST_PROJECT", matches = ".+")
    fun keepsTheOriginalFailedCellAndComparesItsNewReceipt() {
        val target = target()
        val original =
            withClient(target) { client, providers ->
                val request = request(client, providers, target)
                val initial = failedMatrix(client.run(request))
                assertEquals(request, initial.request)
                val correct = initial.cases.single { it.test.id == "correct-distance" }
                assertEquals("passed", correct.status) {
                    correct.diagnostics.joinToString { "${it.code}: ${it.message}" }
                }
                val failed = initial.cases.single { it.test.id == "incorrect-distance" }
                assertEquals("failed", failed.status)
                assertEquals(request.build, failed.build)
                assertEquals(request.destinations.single(), failed.destination)
                val native = checkNotNull(failed.native)
                assertEquals("main", native.roleId)
                assertEquals("local-jvm", native.mode)
                assertFalse(native.assertions.single().passed)
                assertTrue(native.logs.any { Files.readString(Path.of(it)).contains("actual 2.5 m, expected 25.0 m") })
                failed
            }
        withClient(target) { client, _ ->
            val native = checkNotNull(original.native)
            val failed = success(client.retainedTests(checkNotNull(native.matrixReceipt))).single()
            assertEquals(native.cellId, failed.native?.cellId)
            assertEquals(native.assertions, failed.native?.assertions)
            val grant = ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "reviewed retry")
            val retried = failedMatrix(client.rerun(failed, grant)).cases.single()
            assertEquals(failed.test, retried.test)
            assertEquals(failed.build, retried.build)
            assertEquals(failed.destination, retried.destination)
            assertEquals(native.choice, retried.native?.choice)
            assertEquals(native.cellId, retried.native?.cellId)
            assertEquals(native.matrixId, retried.native?.retryOf)
            val before = original.evidence.single()
            val after = retried.evidence.single()
            assertNotEquals(before.receiptId, after.receiptId)
            val compared = success(client.compare(ResultComparison(before, after, "test")))
            assertEquals(before, compared.before)
            assertEquals(after, compared.after)
            assertTrue("test-cell-elapsed" in compared.differences)
        }
    }

    @Test
    @Timeout(UNREAL_AUTOMATION_TIMEOUT_SECONDS)
    @EnabledOnOs(OS.MAC, architectures = ["aarch64"])
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_AUTOMATION_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_AUTOMATION_BUILD", matches = ".+")
    fun runsOnlyTheReviewedCourseEditorAutomationCell() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_AUTOMATION_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("course-editor-tests", project.toUri(), 1),
                ":",
                "course",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                "reviewed-editor-test",
                SourceDialect.KOTLIN,
            )
        val buildReceipt = checkNotNull(System.getenv("SARGA_UNREAL_AUTOMATION_BUILD"))
        withClient(target) { client, providers ->
            val outputs = success(providers.artefacts.browse(ArtefactQuery(target, "sarga.artifact.uri", null, null)))
            val output = outputs.items.single { it.ref.receiptId == buildReceipt }.ref
            val test =
                success(client.discoverBuild(TestBuildSelection(target, output))).single {
                    it.suite == "unreal.automation" && it.id == METASOUND_AUTOMATION_CASE
                }
            val native = checkNotNull(test.native)
            val choice = native.cellChoices.single()
            val destination = native.destinations.single()
            assertEquals("unreal-editor", choice.toolchainId)
            assertEquals("desktop-editor-play", destination.id)
            assertEquals(output.identity, choice.build.digest)
            val grant =
                ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "reviewed MetaSound case")
            val request =
                TestRunRequest(
                    listOf(test),
                    output,
                    listOf(destination),
                    grant,
                    choice.evidenceMode,
                    choice.roleIds,
                    listOf(choice.choiceId),
                )
            val forged = terminal(client.run(request.copy(choiceIds = listOf("forged-choice")))) as Result.Failure
            assertEquals("testing.selection", forged.diagnostics.single().code)

            val cell = success(terminal(client.run(request))).cases.single()
            assertEquals(test, cell.test)
            assertEquals(output, cell.build)
            assertEquals("passed", cell.status)
            val evidence = checkNotNull(cell.native)
            assertEquals(choice, evidence.choice)
            assertEquals("sarga-test-matrix", checkNotNull(evidence.matrixReceipt).format)
            assertTrue(evidence.logs.any { Files.isRegularFile(Path.of(it)) })
        }
    }

    private fun <T> withClient(
        target: TargetRef,
        run: (VerificationClient, SdkProviders) -> T,
    ): T =
        SargaSdkAdapter().use { sdk ->
            GradleAdapter().use { gradle ->
                val providers = success(sdk.bind(target))
                run(VerificationClient(TestingService(providers.testing, gradle)), providers)
            }
        }

    private fun request(
        client: VerificationClient,
        providers: SdkProviders,
        target: TargetRef,
    ): TestRunRequest {
        val build = build(providers, target)
        val cases = success(client.discoverBuild(TestBuildSelection(target, build))).filter { it.suite == "units" }
        assertEquals(setOf("correct-distance", "incorrect-distance"), cases.map { it.id }.toSet())
        val destination = checkNotNull(cases.first().native).destinations.single { it.id == "local-desktop" }
        val choices =
            cases.map { test ->
                checkNotNull(test.native).cellChoices.single { it.evidenceMode == "local-jvm" }
            }
        val grant =
            ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "reviewed distance cases")
        return TestRunRequest(
            cases,
            build,
            listOf(destination),
            grant,
            "local-jvm",
            listOf("main"),
            choices.map {
                it.choiceId
            },
        )
    }

    private fun build(
        providers: SdkProviders,
        target: TargetRef,
    ): ArtefactRef {
        val action = success(providers.build.actions(target)).single { it.id == "compile" }
        val grant =
            ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "compile distance cases")
        val request =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant,
                action,
            )
        val output =
            providers.build
                .build(request)
                .events()
                .use { success(checkNotNull(it.toList().last().terminal)) }
        return (listOfNotNull(output.primary) + output.produced).distinct().single { it.format == "jvm-class-archive" }
    }

    private fun failedMatrix(operation: Operation<TestRunResult>): TestRunResult {
        val events = operation.events().use { it.toList() }
        assertEquals(OperationPhase.FAILED, events.last().phase)
        return checkNotNull(events.lastOrNull { it.snapshot != null }?.snapshot)
    }

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun target(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_DISTANCE_TEST_PROJECT"))).toRealPath()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val root = sandbox.resolve("distance-assertions")
        scaffold(sdk, root)
        for (file in listOf("sarga.project.json", "sarga.run.json")) {
            Files.copy(source.resolve(file), root.resolve(file), REPLACE_EXISTING)
        }
        Files.walk(source.resolve("src")).use { paths ->
            paths.filter(Files::isRegularFile).forEach { path ->
                val destination = root.resolve(source.relativize(path))
                Files.createDirectories(destination.parent)
                Files.copy(path, destination, REPLACE_EXISTING)
            }
        }
        val workspace = WorkspaceRef("distance-assertions", root.toRealPath().toUri(), 1)
        return TargetRef(workspace, ":", "smoke", sdk, "reviewed", SourceDialect.KOTLIN)
    }

    private fun scaffold(
        sdk: String,
        root: Path,
    ) {
        val log = sandbox.resolve("init.log")
        val process =
            ProcessBuilder(sdk, "init", root.toString())
                .directory(sandbox.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            assertTrue(process.waitFor(SCAFFOLD_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}

private const val SCAFFOLD_TIMEOUT_SECONDS = 90L
private const val UNREAL_AUTOMATION_TIMEOUT_SECONDS = 600L
private const val METASOUND_AUTOMATION_CASE =
    "Audio.Metasound.AutoFormat.ComputeNodeOutputFormat.AutoEmptyContainerReturnsDefault"
