package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@Timeout(UNREAL_BUILD_TIMEOUT_SECONDS)
class UnrealBuildActionsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsAnAuthoredUnrealPlanArchiveDistinctFromTheNativePackage() {
        val target = courseTarget()
        val events = buildCoursePlan(target)
        val terminal = events.last()
        val result = value(checkNotNull(terminal.terminal))
        val archive = checkNotNull(result.primary)
        val path = Path.of(archive.uri)
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        assertEquals(setOf("jvm-class-archive", "sarga-plan-archive"), result.produced.map { it.format }.toSet())
        assertEquals("sarga-plan-archive", archive.format)
        assertEquals(setOf(":course-package"), checkNotNull(archive.launch).entries.toSet())
        assertEquals(
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))),
            archive.identity,
        )
        ZipFile(path.toFile()).use { zip ->
            assertTrue(zip.entries().asSequence().any { it.name.endsWith(".splan") })
        }
    }

    @Test
    fun displaysTheSdkSkippedPackageStageWhenTheCourseSourceDoesNotCompile() {
        val target = courseTarget()
        val source = root.resolve(SOURCE_PATH)
        Files.writeString(
            source,
            Files
                .readString(
                    source,
                ).replace("val projects = UnrealProjectApi(calls)", "val projects = unresolvedBuildSymbol"),
        )
        val events = buildCoursePlan(target)
        val compilation = events.single { it.stage == "compile" && it.phase == OperationPhase.FAILED }
        val packaging = events.single { it.stage == "package" }
        val terminal = events.last()
        assertTrue(
            compilation.diagnostics
                .single()
                .message
                .contains("unresolvedBuildSymbol"),
        )
        assertEquals(OperationPhase.SKIPPED, packaging.phase)
        assertTrue(packaging.sequence > compilation.sequence)
        assertTrue(packaging.sequence < terminal.sequence)
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertInstanceOf(Result.Failure::class.java, terminal.terminal)
        assertTrue(terminal.outputs.isEmpty())
    }

    private fun buildCoursePlan(target: TargetRef): List<OperationEvent<BuildOutput>> =
        SargaSdkAdapter().use { sdk ->
            GradleAdapter().use { gradle ->
                val service = BuildService(gradle, sdk)
                val offered = value(service.actions(target)).single { it.id == "plan-archive" }
                val request =
                    BuildRequest(
                        target,
                        offered.variant,
                        offered.roles.first(),
                        offered.platform,
                        offered.architecture,
                        offered.profile,
                        offered.id,
                        ActionGrant(
                            target.workspace,
                            offered.id,
                            true,
                            offered.selectionFingerprint,
                            "Review the Course plan.",
                        ),
                        offered,
                    )
                assertTrue(value(service.validate(request)).isEmpty())
                service.build(request).events().use { it.toList() }
            }
        }

    private fun courseTarget(): TargetRef {
        val project = root.toRealPath()
        Files.createDirectories(project.resolve(SOURCE_PATH).parent)
        for ((file, destination) in mapOf(
            "Course.sarga" to SOURCE_PATH,
            "sarga.project.json" to "sarga.project.json",
            "sarga.run.json" to "sarga.run.json",
        )) {
            checkNotNull(javaClass.getResourceAsStream("/unreal-course/$file")).use { stream ->
                Files.copy(stream, project.resolve(destination))
            }
        }
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(
            WorkspaceRef("course-review", project.toUri(), 1),
            ":",
            "course",
            sdk,
            "course-model",
            SourceDialect.KOTLIN,
        )
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val SOURCE_PATH = "src/main/sarga/example/Course.sarga"
    }
}

private const val UNREAL_BUILD_TIMEOUT_SECONDS = 120L
