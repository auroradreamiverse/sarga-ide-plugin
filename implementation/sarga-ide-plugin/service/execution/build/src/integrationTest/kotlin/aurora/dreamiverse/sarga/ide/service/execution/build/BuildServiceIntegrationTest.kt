package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class BuildServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `preserves the reviewed pack operation documented resources and native reuse`() = withBuild { service, target ->
        val request = request(target, ":sargaPackage__main")
        assertTrue(success(service.validate(request)).isEmpty())
        val operation = service.build(request)
        val events = operation.events().use { it.toList() }
        val build = success(checkNotNull(events.last().terminal))
        assertEquals(request, build.request)
        assertEquals("directory", build.primary?.format)
        assertTrue(Files.isRegularFile(Path.of(checkNotNull(build.primary).uri).resolve("steel.material.json")))
        assertTrue(build.produced.any { it.format == "jar" })
        assertTrue(events.all { it.operationId == operation.id })
        assertTrue(build.produced.all { it.target == target && it.producer == operation.id && it.identity.length == 64 })
        val repeated = service.build(request)
        assertTrue(success(terminal(repeated)).reused)
    }

    @Test
    fun `rejects another target's task and preserves partial results before a failed cook`() = withBuild { service, target ->
        val other = request(target, ":sargaCompile__preview")
        assertEquals("gradle.target-task", failure(service.validate(other)))
        assertEquals("gradle.target-task", failure(terminal(service.build(other))))

        val build = service.build(request(target, ":cookBroken"))
        val events = build.events().use { it.toList() }
        assertEquals(OperationPhase.FAILED, events.last().phase)
        assertTrue(events.any { it.stage == ":sargaCompile__main" && it.outputs.any { file -> file.format == "jar" } })
        assertTrue(events.flatMap { it.diagnostics }.any { it.message.contains("Engine could not cook scene") })
    }

    @Test
    fun `cancels the running Gradle task through the build operation`() = withBuild { service, target ->
        val operation = service.build(request(target, ":holdReview"))
        assertTimeoutPreemptively(Duration.ofSeconds(45)) {
            val running = operation.events().use { events ->
                events.anyMatch { it.stage == ":holdReview" && it.phase == OperationPhase.RUNNING && it.sequence > 1 }
            }
            assertTrue(running)
            assertEquals(Result.Success(Unit), operation.cancel())
            val last = operation.events().use { it.toList().last() }
            assertEquals(OperationPhase.CANCELLED, last.phase)
            assertInstanceOf(Result.Failure::class.java, last.terminal)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_IDE_RECEIPT_CONFIGURATION", matches = "producer\\.json")
    @EnabledIfEnvironmentVariable(named = "SARGA_IDE_RECEIPT_REGISTRY", matches = "registry\\.json")
    fun rejectsMissingPublicationConfigurationBeforeRunningGradle() =
        withBuild { service, target ->
            Files.delete(root.resolve("producer.json"))
            val request = request(target, ":sargaPackage__main")
            assertTrue(success(service.validate(request)).isEmpty())

            val result = service.build(request).events().use { it.toList().single() }
            assertEquals(OperationPhase.FAILED, result.phase)
            assertEquals("artefact.producer", failure(checkNotNull(result.terminal)))
            assertTrue(result.outputs.isEmpty())
            assertTrue(Files.notExists(root.resolve("build/sarga/targets/main")))
        }

    private fun withBuild(run: (BuildService, TargetRef) -> Unit) {
        fixture()
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val approval = ActionGrant(workspace, "gradle.import", true, "", "approved")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = success(terminal(gradle.readModel(workspace, approval))).project
                val target = project.targets.single { it.ref.target == "main" }.ref
                run(BuildService(gradle, sdk), target)
            }
        }
    }

    private fun fixture() {
        Files.writeString(
            root.resolve("producer.json"),
            """{"schemaVersion":1,"workspaceUri":"${root.toUri()}","outputs":[]}""",
        )
        val wrapper = Files.createDirectories(root.resolve("gradle/wrapper"))
        Files.copy(Path.of("../../../../gradle/wrapper/gradle-wrapper.properties"), wrapper.resolve("gradle-wrapper.properties"))
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"prop-library\"")
        val assets = Files.createDirectories(root.resolve("assets"))
        Files.writeString(assets.resolve("steel.material.json"), """{"material":"steel","roughness":0.3}""")
        Files.writeString(root.resolve("build.gradle.kts"), """
            plugins { base }
            val compiled = tasks.register<Jar>("sargaCompile__main") {
                from("assets")
                destinationDirectory.set(layout.buildDirectory.dir("sarga/targets/main/compiled"))
                archiveFileName.set("code.jar")
            }
            tasks.register<Jar>("sargaCompile__preview")
            tasks.register<Sync>("sargaPackage__main") {
                dependsOn(compiled)
                from("assets")
                into(layout.buildDirectory.dir("sarga/targets/main/resources"))
            }
            tasks.register("cookBroken") {
                dependsOn(compiled)
                doLast { throw GradleException("Engine could not cook scene") }
            }
            tasks.register("holdReview") {
                doLast { Thread.sleep(30_000) }
            }
        """.trimIndent())
    }

    private fun request(target: TargetRef, action: String): BuildRequest =
        BuildRequest(target, target.target, "assets", "jvm", "any", null, action,
            ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved"))

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
