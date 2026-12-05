package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import aurora.dreamiverse.sarga.ide.adapter.languageserver.SargaClientComposition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeTestContractIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun retainsRealTestCellAssertionsAndTheirOriginalMatrixOnRetry() {
        val target = rigTestProject()
        SargaClientComposition().use { composition ->
            val clients = requireSuccess(composition.bindClients(target))
            val archive = compileTests(clients.execution, target)
            val catalogue = requireSuccess(clients.verification.discover(target))
            assertEquals(setOf("correct-width", "incorrect-width"), catalogue.map { it.id }.toSet())
            assertEquals(1, catalogue.map { checkNotNull(it.native).catalogueRevision }.distinct().size)

            val selection = RunDestinationQuery(target, role = "main")
            val destination =
                requireSuccess(clients.execution.runCatalogue.destinationOptions(selection))
                    .single { it.id == "local-desktop" }
            val grant = approve(target, "testing.run")
            val request = TestRunRequest(catalogue, archive, listOf(destination), grant, "local-jvm", listOf("main"))
            val cases = failedMatrix(clients.verification.run(request)).cases
            assertEquals("passed", cases.single { it.test.id == "correct-width" }.status)
            val failure = cases.single { it.test.id == "incorrect-width" }
            val cell = checkNotNull(failure.native)
            assertEquals("main", cell.roleId)
            assertEquals("width", cell.assertions.single().id)
            assertEquals(false, cell.assertions.single().passed)
            assertTrue(cell.logs.any { Files.readString(Path.of(it)).contains("actual 2.5 m, expected 25.0 m") })

            val retried = failedMatrix(clients.verification.rerun(failure, grant)).cases.single()
            assertEquals(failure.test, retried.test)
            assertEquals(cell.cellId, retried.native?.cellId)
            assertEquals(cell.matrixId, retried.native?.retryOf)
            assertNotEquals(failure.evidence.single().receiptId, retried.evidence.single().receiptId)
            assertEquals(
                retried.evidence.single(),
                requireSuccess(clients.creative.open(retried.evidence.single())).ref,
            )
        }
    }

    private fun compileTests(
        execution: ExecutionClientApi,
        target: TargetRef,
    ): ArtefactRef {
        val action = requireSuccess(execution.buildCatalogue.actions(target)).single { it.id == "compile" }
        val request =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                approve(target, action.id, action.selectionFingerprint),
                action,
            )
        return execution.build(request).events().use { events ->
            val output = requireSuccess(checkNotNull(events.toList().last().terminal))
            output.produced.single { it.format == "jvm-class-archive" }
        }
    }

    private fun failedMatrix(operation: Operation<TestRunResult>): TestRunResult =
        operation.events().use { events ->
            val rows = events.toList()
            assertEquals(OperationPhase.FAILED, rows.last().phase)
            rows.mapNotNull { it.snapshot }.last()
        }

    private fun rigTestProject(): TargetRef {
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val project = sandbox.toRealPath().resolve("rig-width")
        val log = sandbox.resolve("starter.log")
        val starter =
            ProcessBuilder(sdk, "init", project.toString())
                .directory(sandbox.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            assertTrue(starter.waitFor(SDK_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(0, starter.exitValue(), Files.readString(log))
        } finally {
            if (starter.isAlive) starter.destroyForcibly()
        }
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],
             "targets":[{"id":":main","kind":"MODEL","providerClass":"example.MainModel"},
                        {"id":":smoke","kind":"TEST","testMainClass":"example.SmokeKt"}]}
            """.trimIndent(),
        )
        Files.writeString(project.resolve("sarga.run.json"), caseDeclarations)
        Files.writeString(project.resolve("src/test/sarga/example/Smoke.sarga"), rigTest)
        return projectTarget(project, "smoke", sdk)
    }

    private companion object {
        const val SDK_TIMEOUT_SECONDS = 120L
        val caseDeclarations =
            """
            {"testCases":[
                {"suiteId":"rig","caseId":"correct-width","target":":smoke",
                 "arguments":["correct-width","2.5"],"source":"src/test/sarga/example/Smoke.sarga"},
                {"suiteId":"rig","caseId":"incorrect-width","target":":smoke",
                 "arguments":["incorrect-width","25.0"],"source":"src/test/sarga/example/Smoke.sarga"}]}
            """.trimIndent()
        val rigTest =
            """
            package example

            import aurora.dreamiverse.sarga.libraries.foundation.quantities.model.Length

            fun main(args: Array<String>) {
                val case = args[0]
                val expected = args[1].toDouble()
                val metres = Length.centimeters(250.0).inMeters()
                val passed = metres == expected
                println("SARGA_TEST_V1 {\"schemaVersion\":1,\"suiteId\":\"rig\",\"caseId\":\"${'$'}case\"," +
                    "\"assertions\":[{\"id\":\"width\",\"passed\":${'$'}passed," +
                    "\"message\":\"actual ${'$'}metres m, expected ${'$'}expected m\"}]}")
            }
            """.trimIndent()
    }
}
