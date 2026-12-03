package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class SdkLotusBandIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(NATIVE_TIMEOUT_SECONDS)
    fun compilesAndLaunchesTheDeclaredLotusBandOperation() {
        val project = copyLotusProject()
        val target = target(project)
        SargaSdkAdapter().use { adapter ->
            val approvedBuild =
                BuildRequest(
                    target,
                    target.target,
                    "component",
                    "jvm",
                    "any",
                    null,
                    "compile",
                    grant(target, "compile"),
                )
            assertTrue(value(adapter.check(approvedBuild)).isEmpty())
            val compile = adapter.build(approvedBuild)
            val output = complete(compile)
            val archive = checkNotNull(output.primary)
            assertEquals(approvedBuild, output.request)
            assertEquals(compile.id, archive.producer)
            assertEquals(listOf(archive), output.produced)
            assertRegisteredArchive(adapter, target, archive)

            val approval = grant(target, "run")
            val request =
                LaunchRequest(
                    target,
                    archive,
                    "local",
                    target.target,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    false,
                    approval,
                )
            val plan = value(adapter.resolve(request))
            val launched = adapter.launch(plan, approval)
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
        assertTrue(value(artefacts.browse(query.copy(producer = "previous"))).items.isEmpty())
        assertTrue(value(artefacts.browse(query.copy(format = "splan"))).items.isEmpty())
        assertTrue(
            value(artefacts.browse(query.copy(target = target.copy(graphFingerprint = "older")))).items.isEmpty(),
        )
        assertEquals(archive, value(artefacts.open(archive)).ref)
    }

    private fun copyLotusProject(): Path {
        val repository = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT")))
        val original = repository.resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-band")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { name -> Files.copy(original.resolve(name), project.resolve(name)) }
        Files.walk(original.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(original.relativize(path))) }
        }
        return project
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
    }
}
