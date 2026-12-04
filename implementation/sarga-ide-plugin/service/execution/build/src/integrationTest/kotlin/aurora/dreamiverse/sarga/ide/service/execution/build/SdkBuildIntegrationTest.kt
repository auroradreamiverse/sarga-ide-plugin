package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class SdkBuildIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun compilesTheAuthoredLotusRingBandAndVerifiesItsClassArchive() {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { adapter ->
                val target = lotusBand()
                val service = BuildService(gradle, adapter)
                val grant = ActionGrant(target.workspace, "compile", true, target.graphFingerprint, "approved")
                val build = BuildRequest(target, target.target, "model", "jvm", "any", null, "compile", grant)
                assertTrue(success(service.validate(build)).isEmpty())

                val declined = build.copy(grant = grant.copy(trusted = false))
                val rejected = service.build(declined)
                val rejection = rejected.events().use { it.toList().single() }
                assertEquals(rejected.id, rejection.operationId)
                assertEquals("build.unapproved", rejection.diagnostics.single().code)
                assertTrue(rejection.outputs.isEmpty())
                assertEquals(Result.Success(Unit), rejected.cancel())
                assertInstanceOf(Result.Failure::class.java, service.validate(declined))
                assertInstanceOf(Result.Failure::class.java, service.validate(build.copy(platform = "Android")))

                val operation = service.build(build)
                val result = success(operation.events().use { checkNotNull(it.toList().last().terminal) })
                assertEquals(build, result.request)
                val archive = checkNotNull(result.primary)
                assertEquals(operation.id, archive.producer)
                ZipFile(Path.of(archive.uri).toFile()).use { file ->
                    assertTrue(file.entries().asSequence().any { it.name.endsWith("/LotusBandModel.class") })
                }
            }
        }
    }

    private fun lotusBand(): TargetRef {
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(root.resolve("lotus-band")).toRealPath()
        val files =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
        files.forEach { file -> Files.copy(source.resolve(file), project.resolve(file)) }
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, project.resolve(source.relativize(path))) }
        }
        val workspace = WorkspaceRef("review", project.toUri(), 1)
        return TargetRef(workspace, ":", "band", sdk, "lotus-band-review", SourceDialect.KOTLIN)
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
