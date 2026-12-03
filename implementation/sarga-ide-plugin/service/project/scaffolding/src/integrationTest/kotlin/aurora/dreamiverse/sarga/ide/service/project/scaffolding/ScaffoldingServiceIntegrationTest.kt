package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class ScaffoldingServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `previews the SDK project and launches creation with the exact reviewed bytes`() = useService { service ->
        val requested = request("gallery").copy(
            starter = "default", modules = listOf("assets:props"), targets = listOf("main", "smoke"),
        )
        val starter =
            SargaSdkAdapter().use { sdk ->
                success(sdk.prepareScaffold(requested)).associateBy { it.relativePath }
            }
        val preview = success(service.preview(requested))
        val root = Path.of(preview.destination)
        assertFalse(Files.exists(root))
        assertTrue(preview.changes.any { Path.of(it.path).fileName.toString() == "gradle-wrapper.jar" })
        assertTrue(preview.changes.any { Path.of(it.path).fileName.toString() == "gradlew" && it.executable })
        val changed = preview.changes.toMutableList()
        changed[0] = changed[0].copy(after = Bytes("tampered".encodeToByteArray()))
        assertInstanceOf(Result.Failure::class.java, service.create(preview.copy(changes = changed), grant(preview)))
        assertInstanceOf(Result.Failure::class.java, service.create(preview, grant(preview).copy(trusted = false)))
        assertFalse(Files.exists(root))

        assertEquals(preview.destination, success(service.create(preview, grant(preview))))
        preview.changes.forEach { assertArrayEquals(it.after.toByteArray(), Files.readAllBytes(Path.of(it.path))) }
        assertTrue(Files.isRegularFile(root.resolve("assets/props/build.gradle.kts")))
        assertTrue(Files.readString(root.resolve("settings.gradle.kts")).contains("include(\":assets:props\")"))
        assertTrue(Files.readString(root.resolve("gradle.properties")).contains("sarga.dialect=kotlin"))
        for (path in listOf("build.gradle.kts", "gradle/libs.versions.toml")) {
            assertArrayEquals(starter.getValue(path).content.toByteArray(), Files.readAllBytes(root.resolve(path)))
        }
        val moduleBuild = Files.readString(root.resolve("assets/props/build.gradle.kts"))
        assertEquals("plugins {\n    alias(libs.plugins.sarga)\n}\n", moduleBuild)
    }

    @Test
    fun `creates an empty Java workspace without the wrapper and adds a nested module`() = useService { service ->
        val preview = success(service.preview(request("gallery").copy(dialect = SourceDialect.JAVA, wrapper = false)))
        val project = Path.of(success(service.create(preview, grant(preview))))
        assertTrue(Files.readString(project.resolve("gradle.properties")).contains("sarga.dialect=java"))
        assertFalse(Files.exists(project.resolve("gradlew")))
        assertFalse(Files.exists(project.resolve("src")))
        val workspace = WorkspaceRef("gallery", project.toUri(), 1)
        val addModule = request("assets").copy(workspace = workspace, parent = project.toUri(), kind = "module", dialect = SourceDialect.JAVA)
        val offered = success(service.preview(addModule))
        val module = Path.of(success(service.create(offered, grant(offered))))
        val submodule = addModule.copy(name = "props", parent = module.toUri(), kind = "submodule", parentModule = ":assets")
        val subPlan = success(service.preview(submodule))
        val settings = project.resolve("settings.gradle.kts")
        Files.writeString(settings, Files.readString(settings) + "\n// Artist settings changed\n")
        assertInstanceOf(Result.Failure::class.java, service.create(subPlan, grant(subPlan)))
        assertFalse(Files.exists(Path.of(subPlan.destination)))
        assertTrue(Files.readString(settings).endsWith("// Artist settings changed\n"))

        val refreshed = success(service.preview(submodule))
        assertEquals(refreshed.destination, success(service.create(refreshed, grant(refreshed))))
        assertTrue(Files.readString(settings).contains("include(\":assets:props\")"))
    }

    @Test
    fun `reports unsupported capabilities, syntax mismatches and invalid names at preview`() = useService { service ->
        val unsupported = failure(service.preview(request("gallery").copy(capabilities = setOf("mobile", "unreal"))))
        assertTrue(unsupported.diagnostics.single().message.contains("mobile, unreal"))
        val javaStarter = failure(service.preview(request("gallery").copy(dialect = SourceDialect.JAVA, starter = "default")))
        assertTrue(javaStarter.diagnostics.single().message.contains("empty Java project"))
        assertInstanceOf(Result.Failure::class.java, service.preview(request("../escape")))
    }

    private fun useService(run: (ScaffoldingService) -> Unit) {
        GradleAdapter().use { gradle -> SargaSdkAdapter().use { sdk -> run(ScaffoldingService(sdk, gradle)) } }
    }

    private fun request(name: String): ScaffoldRequest =
        ScaffoldRequest(WorkspaceRef("review", root.toUri(), 1), root.toUri(), name, "project",
            System.getenv("SARGA_SDK_EXECUTABLE"), SourceDialect.KOTLIN, null, emptyList(), emptySet(), emptyList(), true)

    private fun grant(plan: ScaffoldPlan): ActionGrant =
        ActionGrant(plan.workspace, "project.create", true, plan.fingerprint, "approved")

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    private fun failure(result: Result<*>): Result.Failure = assertInstanceOf(Result.Failure::class.java, result)
}
