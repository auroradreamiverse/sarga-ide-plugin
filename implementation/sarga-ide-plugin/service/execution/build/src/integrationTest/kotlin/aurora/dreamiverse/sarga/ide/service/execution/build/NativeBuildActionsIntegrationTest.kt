package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(NATIVE_BUILD_ACTION_TIMEOUT_SECONDS)
class NativeBuildActionsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun buildsTheReviewedLotusPlanArchiveThroughTheBuildService() {
        val target = copyTarget()
        withService { service ->
            val actions = value(service.actions(target))
            val compile = actions.single { it.id == "compile" }
            val archive = actions.single { it.id == "plan-archive" }
            assertNotEquals(compile.selectionFingerprint, archive.selectionFingerprint)
            assertEquals(listOf("compile", "package"), archive.stages)
            val build = request(target, archive)
            assertTrue(value(service.validate(build)).isEmpty())
            val operation = service.build(build)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            val result = value(checkNotNull(terminal.terminal))
            assertEquals(OperationPhase.COMPLETED, terminal.phase)
            assertEquals(build, result.request)
            assertEquals(setOf("jvm-class-archive", "sarga-plan-archive"), result.produced.map { it.format }.toSet())
            val output = checkNotNull(result.primary)
            assertEquals("sarga-plan-archive", output.format)
            assertEquals("${output.nativeOperationId}.package", output.receiptId)
            assertTrue(events.any { it.stage == "package" && it.outputs.contains(output) })
            ZipFile(Path.of(output.uri).toFile()).use { zip ->
                assertTrue(zip.entries().asSequence().any { !it.isDirectory && it.name.endsWith(".splan") })
            }
        }
    }

    @Test
    fun rejectsAnAlteredSelectionAndAnEarlierInputRevision() {
        val target = copyTarget()
        withService { service ->
            val action = value(service.actions(target)).single { it.id == "compile" }
            val build = request(target, action)
            val changed = build.copy(platform = "altered-platform")
            val unauthorized = assertInstanceOf(Result.Failure::class.java, service.validate(changed))
            assertEquals("build.selection", unauthorized.diagnostics.single().code)

            val band =
                Path
                    .of(
                        checkNotNull(target.moduleRoot),
                    ).resolve("src/main/sarga/artwork/lotus/models/band/RingBand.sarga")
            Files.writeString(band, "\n// Revised band review\n", APPEND)
            val fresh = value(service.actions(target)).single { it.id == "compile" }
            assertNotEquals(action.inputRevision, fresh.inputRevision)
            val obsolete = service.build(build).events().use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, obsolete.phase)
            assertEquals("sdk.build-selection-stale", obsolete.diagnostics.single().code)
            assertTrue(obsolete.outputs.isEmpty())
        }
    }

    private fun copyTarget(): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT")))
        val module = source.resolve("lotus-ring")
        val parent = root.toRealPath()
        val project = Files.createDirectory(parent.resolve("lotus-ring"))
        Files.copy(source.resolve("sarga.project.json"), parent.resolve("sarga.project.json"))
        for (file in listOf(
            "sarga.build.json",
            "sarga.run.json",
            "sarga.project.json",
            "blender-package.local.properties",
        )) {
            Files.copy(module.resolve(file), project.resolve(file))
        }
        Files.walk(module.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(module.relativize(path))) }
        }
        val declared = Files.readAllBytes(project.resolve("sarga.project.json"))
        val graph = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(declared))
        val workspace = WorkspaceRef("lotus-build", parent.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":lotus-ring", "component-band", sdk, graph, SourceDialect.KOTLIN, project.toUri())
    }

    private fun request(
        target: TargetRef,
        action: BuildAction,
    ): BuildRequest =
        BuildRequest(
            target,
            action.variant,
            action.roles.first(),
            action.platform,
            action.architecture,
            action.profile,
            action.id,
            ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "approved"),
            action,
        )

    private fun withService(run: (BuildService) -> Unit) {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk -> run(BuildService(gradle, sdk)) }
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val NATIVE_BUILD_ACTION_TIMEOUT_SECONDS = 180L
