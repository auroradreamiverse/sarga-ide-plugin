package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestMatrixQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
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
                val cases = success(providers.testing.discover(target, build))
                val choices = cases.map { test ->
                    checkNotNull(test.native?.cellChoices).single { it.evidenceMode == "local-jvm" }
                }
                assertTrue(choices.all { it.destinationId == "local-desktop" && it.roles == listOf("main") &&
                    it.buildReceiptId == build.receiptId && it.buildDigest == build.identity && it.availability == "supported" })
                val destination =
                    success(providers.run.destinationOptions(RunDestinationQuery(target))).single {
                        it.id ==
                            "local-desktop"
                    }
                val grant =
                    ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "reviewed units")
                val request = TestRunRequest(cases, build, listOf(destination), grant, "local-jvm", listOf("main"),
                    choices.map { it.choiceId })
                val events = testing.run(request).events().use { it.toList() }
                assertEquals(OperationPhase.FAILED, events.last().phase)
                val matrix = checkNotNull(events.lastOrNull { it.snapshot != null }?.snapshot)
                assertEquals("passed", matrix.cases.single { it.test.id == "correct-distance" }.status)
                val failed = matrix.cases.single { it.test.id == "incorrect-distance" }
                assertEquals("failed", failed.status)
                val cell = checkNotNull(failed.native)
                assertEquals("main", cell.roleId)
                assertEquals(false, cell.assertions.single().passed)
                assertTrue(cell.logs.any { Files.readString(Path.of(it)).contains("actual 2.5 m, expected 25.0 m") })
                val priorReceipt = checkNotNull(cell.matrixReceipt)
                val again = SargaSdkAdapter().use { reconnected ->
                    val reopened = success(reconnected.bind(target))
                    val matrix = success(reopened.testing.openMatrix(TestMatrixQuery(priorReceipt, cell.cellId, retryPlan = true)))
                    assertEquals(build.identity, matrix.buildDigest)
                    assertEquals("failed", matrix.cells.single().attempts.single().status)
                    val review = checkNotNull(matrix.retryPlan)
                    TestingService(reopened.testing, gradle).rerun(failed.copy(native = cell.copy(retainedReview = review)), grant)
                        .events().use { it.toList() }
                }
                assertEquals(OperationPhase.FAILED, again.last().phase)
                val retried = checkNotNull(again.lastOrNull { it.snapshot != null }?.snapshot).cases.single()
                assertEquals(failed.test, retried.test)
                assertEquals(cell.cellId, retried.native?.cellId)
                assertEquals(cell.matrixId, retried.native?.retryOf)
                val newer = checkNotNull(retried.native?.matrixReceipt)
                val history = success(providers.testing.openMatrix(TestMatrixQuery(newer, cell.cellId)))
                assertEquals(listOf("failed", "failed"), history.cells.single().attempts.map { it.status })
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
            }
        }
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
