package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkTestMatrixIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun preservesActualAssertionsAndRetriesOnlyTheFailedConversion() {
        val target = prepare()
        SargaSdkAdapter().use { sdk ->
            GradleAdapter().use { gradle ->
                val providers = success(sdk.bind(target))
                val build = compile(providers, target)
                val testing = TestingService(providers.testing, gradle)
                verifyBuildChoices(testing, target, build)
                val destination =
                    success(providers.run.destinationOptions(RunDestinationQuery(target))).single {
                        it.id ==
                            "local-desktop"
                    }
                val grant =
                    ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "reviewed units")
                val cases = success(providers.testing.discover(target))
                val request = TestRunRequest(cases, build, listOf(destination), grant, "local-jvm", listOf("main"))
                val events = testing.run(request).events().use { it.toList() }
                assertEquals(OperationPhase.FAILED, events.last().phase)
                val matrix = checkNotNull(events.lastOrNull { it.snapshot != null }?.snapshot)
                val passed = matrix.cases.single { it.test.id == "correct-distance" }
                assertEquals("passed", passed.status)
                val failed = matrix.cases.single { it.test.id == "incorrect-distance" }
                assertEquals("failed", failed.status)
                val cell = checkNotNull(failed.native)
                assertEquals("main", cell.roleId)
                assertEquals(false, cell.assertions.single().passed)
                assertTrue(cell.logs.any { Files.readString(Path.of(it)).contains("actual 2.5 m, expected 25.0 m") })
                assertRetryRejected(testing.rerun(passed, grant), "testing.retry")
                assertRetryRejected(testing.rerun(failed, grant.copy(trusted = false)), "testing.unapproved")
                val again = testing.rerun(failed, grant).events().use { it.toList() }
                assertEquals(OperationPhase.FAILED, again.last().phase)
                val retried =
                    checkNotNull(
                        again.lastOrNull { it.snapshot != null }?.snapshot,
                    ) { again.last().diagnostics.toString() }
                        .cases
                        .single()
                assertEquals(failed.test, retried.test)
                assertEquals(cell.cellId, retried.native?.cellId)
                assertEquals(cell.matrixId, retried.native?.retryOf)
                val before = failed.evidence.single()
                val after = retried.evidence.single()
                assertEquals(before, success(providers.artefacts.open(before)).ref)
                assertEquals(after, success(providers.artefacts.open(after)).ref)
                assertTrue(
                    "test-cell-elapsed" in
                        success(
                            testing.compare(ResultComparison(before, after, "test")),
                        ).differences,
                )
                verifyRetainedMatrix(gradle, failed)
            }
        }
    }

    private fun verifyBuildChoices(
        testing: TestingService,
        target: TargetRef,
        build: ArtefactRef,
    ) {
        val selected = TestBuildSelection(target, build)
        val offered = success(testing.discoverBuild(selected))
        assertEquals(setOf("correct-distance", "incorrect-distance"), offered.map { it.id }.toSet())
        val invalid =
            listOf(
                build.copy(identity = ""),
                build.copy(target = target.copy(target = "previous")),
                build.copy(receiptId = null),
            )
        for (other in invalid) {
            assertEquals("testing.build", failure(testing.discoverBuild(selected.copy(build = other))))
        }
    }

    private fun verifyRetainedMatrix(
        gradle: GradleAdapter,
        failed: TestCaseResult,
    ) {
        val cell = checkNotNull(failed.native)
        val matrix = checkNotNull(cell.matrixReceipt)
        SargaSdkAdapter().use { fresh ->
            val testing = TestingService(success(fresh.bind(failed.test.target)).testing, gradle)
            val archived = success(testing.retainedTests(matrix)).single()
            assertEquals(failed.test.id, archived.test.id)
            assertEquals(failed.test.suite, archived.test.suite)
            assertEquals(failed.test.target, archived.test.target)
            assertEquals(failed.build?.receiptId, archived.build?.receiptId)
            assertEquals(failed.build?.identity, archived.build?.identity)
            assertEquals(cell.matrixId, archived.native?.matrixId)
            assertEquals(cell.cellId, archived.native?.cellId)
            assertEquals(cell.assertions, archived.native?.assertions)
            val invalid =
                listOf(
                    matrix.copy(identity = ""),
                    matrix.copy(format = "jvm-class-archive"),
                    matrix.copy(receiptId = null),
                )
            for (other in invalid) {
                assertEquals("testing.matrix", failure(testing.retainedTests(other)))
            }
        }
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun assertRetryRejected(
        operation: Operation<TestRunResult>,
        code: String,
    ) {
        val terminal = operation.events().use { it.toList().single().terminal } as Result.Failure
        assertEquals(code, terminal.diagnostics.single().code)
    }

    private fun compile(
        providers: SdkProviders,
        target: TargetRef,
    ): ArtefactRef {
        val action = success(providers.build.actions(target)).single { it.id == "compile" }
        val grant = ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "compile units")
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
        return providers.build.build(request).events().use { events ->
            val rows = events.toList()
            val output = success(checkNotNull(rows.last().terminal))
            (listOfNotNull(output.primary) + output.produced).distinct().single { it.format == "jvm-class-archive" }
        }
    }

    private fun prepare(): TargetRef {
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        val project = sandbox.resolve("distance-assertions")
        val log = sandbox.resolve("init.log")
        val init =
            ProcessBuilder(sdk, "init", project.toString())
                .directory(sandbox.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            assertTrue(init.waitFor(SDK_INIT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(0, init.exitValue(), Files.readString(log))
        } finally {
            if (init.isAlive) init.destroyForcibly()
        }
        Files.writeString(
            project.resolve("sarga.project.json"),
            """{"projects":[{"directory":"","projectPath":":"}],"schemaVersion":1,"targets":[""" +
                """{"id":":main","kind":"MODEL","providerClass":"example.MainModel"},""" +
                """{"id":":smoke","kind":"TEST","testMainClass":"example.SmokeKt"}]}""",
        )
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"testCases":[
                {"suiteId":"units","caseId":"correct-distance","target":":smoke",
                 "arguments":["correct-distance","2.5"],"source":"src/test/sarga/example/Smoke.sarga"},
                {"suiteId":"units","caseId":"incorrect-distance","target":":smoke",
                 "arguments":["incorrect-distance","25.0"],"source":"src/test/sarga/example/Smoke.sarga"}]}""",
        )
        Files.writeString(
            project.resolve("src/test/sarga/example/Smoke.sarga"),
            """
            package example

            import aurora.dreamiverse.sarga.libraries.foundation.quantities.model.Length

            fun main(args: Array<String>) {
                val case = args[0]
                val expected = args[1].toDouble()
                val metres = Length.centimeters(250.0).inMeters()
                val passed = metres == expected
                println("SARGA_TEST_V1 {\"schemaVersion\":1,\"suiteId\":\"units\",\"caseId\":\"${'$'}case\"," +
                    "\"assertions\":[{\"id\":\"length\",\"passed\":${'$'}passed,\"message\":\"actual ${'$'}metres m, expected ${'$'}expected m\"}]}")
            }
            """.trimIndent(),
        )
        return TargetRef(WorkspaceRef("units", project.toUri(), 1), ":", "smoke", sdk, "reviewed", SourceDialect.KOTLIN)
    }

    private companion object {
        const val SDK_INIT_TIMEOUT_SECONDS = 90L
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
