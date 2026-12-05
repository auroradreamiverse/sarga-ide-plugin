package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class GradleTaskExecutionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @TempDir
    lateinit var externalLogs: Path

    @Test
    fun reportsStageReceiptsAndReusesAnUnchangedTask() =
        withBuild { adapter, target ->
            val task = request(target, ":sargaStageInputs__main")
            val build = BuildRequest(target, "main", "preview", "desktop", "arm64", null, task.taskPath, task.grant)
            val approved = task.copy(arguments = listOf("--build-cache"), build = build)
            val initial = adapter.invoke(approved)
            val events = events(initial)
            val output = value(events)

            assertEquals(build, output.request)
            assertEquals(listOf("directory", "directory", "stage-inputs"), output.produced.map { it.format })
            assertEquals(output.produced.first(), output.primary)
            assertTrue(output.produced.all { it.target == target && it.producer == initial.id })
            assertEquals("asset", Files.readString(Path.of(checkNotNull(output.primary).uri).resolve("asset.txt")))
            assertEquals(
                output.produced,
                events.single { it.elapsed != null && it.phase == OperationPhase.COMPLETED }.outputs,
            )
            assertFalse(output.reused)

            val rerun = events(adapter.invoke(approved))
            val reused = value(rerun)
            assertTrue(reused.reused)
            assertTrue(rerun.any { it.stage == task.taskPath && it.phase == OperationPhase.REUSED })
            assertEquals(output.produced.map { it.identity }, reused.produced.map { it.identity })

            value(events(adapter.invoke(request(target, ":cleanStagedInputs"))))
            assertFalse(Files.exists(Path.of(checkNotNull(output.primary).uri)))
            val restored = value(events(adapter.invoke(approved)))
            assertTrue(restored.reused)
            assertEquals(output.produced.map { it.identity }, restored.produced.map { it.identity })
            assertEquals("asset", Files.readString(Path.of(checkNotNull(restored.primary).uri).resolve("asset.txt")))
        }

    @Test
    fun distinguishesNativeTaskFailureMissingReceiptsAndUnreportedOutput() =
        withBuild { adapter, target ->
            val failed = events(adapter.invoke(request(target, ":reviewFailure")))
            assertEquals("gradle.task-failed", failure(failed).code)
            assertTrue(failure(failed).message.contains("Preview scene lacks a camera."))
            assertFalse(failed.any { it.stage == "gradle.test-log" })

            val missing = events(adapter.invoke(request(target, ":sargaValidate__main")))
            assertEquals("gradle.output-missing", failure(missing).code)

            val skipped = events(adapter.invoke(request(target, ":skipPreview")))
            assertTrue(skipped.any { it.phase == OperationPhase.SKIPPED })
            val output = value(skipped)
            assertEquals(null, output.primary)
            assertEquals("gradle.output-unreported", output.diagnostics.single().code)
            assertEquals("warning", output.diagnostics.single().severity)
        }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun rejectsPackagedResourcesThatContainSymbolicLinks() =
        withBuild { adapter, target ->
            val resourceDirectory = Files.createDirectories(root.resolve("build/sarga/targets/main/resources"))
            val externalAsset = Files.writeString(externalLogs.resolve("private-preview.blend"), "private preview")
            Files.createSymbolicLink(resourceDirectory.resolve("preview.blend"), externalAsset)

            val events = events(adapter.invoke(request(target, ":sargaPackage__main")))
            val receiptFailure = events.flatMap { it.diagnostics }.single { it.code == "gradle.output-read" }
            assertTrue(receiptFailure.message.contains("Native output contains a symbolic link"))
            assertEquals("gradle.output-missing", failure(events).code)
            assertTrue(events.all { it.outputs.isEmpty() })
        }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun refusesToWriteNativeTestLogsOutsideTheWorkspace() =
        withBuild { adapter, target ->
            val logParent = Files.createDirectories(root.resolve("build/sarga/ide"))
            Files.createSymbolicLink(logParent.resolve("test-runs"), externalLogs)

            val events = events(adapter.invoke(request(target, ":sargaTest__main")))
            val diagnostic = failure(events)
            assertEquals("gradle.failed", diagnostic.code)
            assertTrue(diagnostic.message.contains("The test log directory must be inside the Gradle workspace."))
            assertTrue(events.all { it.outputs.isEmpty() })
            assertEquals(0L, Files.list(externalLogs).use { it.count() })
        }

    @Test
    fun preservesFullNativeTestLogsAndLimitsTheFailureDiagnostic() =
        withBuild { adapter, target ->
            val operation = adapter.invoke(request(target, ":sargaTest__main"))
            val events = events(operation)
            val diagnostic = failure(events)
            val logs = events.single { it.stage == "gradle.test-log" }.outputs
            val (stdout, stderr) = logs.map { Files.readString(Path.of(it.uri)) }

            assertEquals("gradle.task-failed", diagnostic.code)
            assertTrue(diagnostic.message.contains("Run ended with a missing scene."))
            assertFalse(diagnostic.message.contains("first native error"))
            assertTrue(events.any { event -> event.diagnostics.any { it.code == "gradle.stage-failed" } })
            assertTrue(stdout.contains("Checking preview scene"))
            assertTrue(stderr.contains("first native error"))
            assertTrue(stderr.contains("Run ended with a missing scene."))
            assertTrue(logs.all { it.format == "log" && it.producer == operation.id })
        }

    @Test
    @Timeout(CANCELLATION_TIMEOUT_SECONDS)
    fun cancelsTheNativeBuildAfterTheSelectedTaskStarts() =
        withBuild { adapter, target ->
            val task = ":slowPreview"
            val operation = adapter.invoke(request(target, task))
            try {
                val began =
                    operation.events().use { stream ->
                        stream
                            .filter { it.stage == task && it.phase == OperationPhase.RUNNING }
                            .skip(1)
                            .findFirst()
                            .isPresent
                    }
                assertTrue(began)
            } finally {
                assertEquals(Result.Success(Unit), operation.cancel())
            }
            val events = events(operation)
            assertEquals(OperationPhase.CANCELLED, events.last().phase)
            assertEquals("gradle.cancelled", failure(events).code)
            assertTrue(events.all { it.outputs.isEmpty() })
        }

    private fun withBuild(run: (GradleAdapter, TargetRef) -> Unit) {
        Files.writeString(
            root.resolve("settings.gradle.kts"),
            """
            rootProject.name = "preview"
            buildCache { local { directory = rootDir.resolve(".preview-cache") } }
            """.trimIndent(),
        )
        Files.writeString(root.resolve("build.gradle.kts"), buildScript)
        val workspace = WorkspaceRef("preview", root.toRealPath().toUri(), 1L)
        val approval = ActionGrant(workspace, "gradle.import", true, "", "reviewed import")
        GradleAdapter().use { adapter ->
            val model = value(events(adapter.readModel(workspace, approval)))
            run(
                adapter,
                model.project.targets
                    .single()
                    .ref,
            )
        }
    }

    private fun request(
        target: TargetRef,
        task: String,
    ): GradleTaskRequest =
        GradleTaskRequest(
            target,
            task,
            emptyList(),
            ActionGrant(target.workspace, task, true, target.graphFingerprint, "reviewed task"),
        )

    private fun <T> events(operation: Operation<T>): List<OperationEvent<T>> = operation.events().use { it.toList() }

    private fun <T> value(events: List<OperationEvent<T>>): T =
        when (val terminal = checkNotNull(events.last().terminal)) {
            is Result.Success -> terminal.value
            is Result.Failure -> error(terminal.diagnostics.joinToString { it.message })
        }

    private fun failure(events: List<OperationEvent<BuildOutput>>) =
        (events.last().terminal as Result.Failure).diagnostics.single()

    private companion object {
        const val CANCELLATION_TIMEOUT_SECONDS = 60L

        val buildScript =
            """
            tasks.register("sargaCompile__main")
            tasks.register("sargaValidate__main") { doLast { println("Validate preview inputs") } }
            tasks.register("sargaStageInputs__main") {
                val destination = layout.buildDirectory.dir("sarga/targets/main")
                outputs.dir(destination)
                outputs.cacheIf { true }
                doLast {
                    val target = destination.get().asFile
                    target.resolve("inputs").mkdirs()
                    target.resolve("inputs/asset.txt").writeText("asset")
                    target.resolve("resource-snapshot").mkdirs()
                    target.resolve(".stage-inputs").writeText("staged")
                }
            }
            tasks.register<Delete>("cleanStagedInputs") { delete(layout.buildDirectory.dir("sarga/targets/main")) }
            tasks.register("skipPreview") { onlyIf { false } }
            tasks.register("slowPreview") { doLast { Thread.sleep(25_000) } }
            tasks.register("reviewFailure") { doLast { error("Preview scene lacks a camera.") } }
            tasks.register("sargaPackage__main") { doLast { println("Package preview resources") } }
            tasks.register("sargaTest__main") {
                doLast {
                    println("Checking preview scene")
                    logger.error("first native error\n" + "x".repeat(70_000))
                    error("Run ended with a missing scene.")
                }
            }
            """.trimIndent()
    }
}
