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
        val approval = grant(preview)
        val declined =
            listOf(
                approval.copy(trusted = false),
                approval.copy(action = "project.preview"),
                approval.copy(workspace = approval.workspace.copy(revision = approval.workspace.revision + 1)),
                approval.copy(selectionFingerprint = "another-preview"),
                approval.copy(confirmation = ""),
            )
        for (invalid in declined) {
            val rejection = failure(service.create(preview, invalid))
            assertEquals("scaffold.create", rejection.diagnostics.single().code)
        }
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

    @Test
    fun createsAKotlinSampleBelowACustomGradleModuleDirectory() =
        useService { service ->
            val initial = success(service.preview(request("gallery")))
            val project = Path.of(success(service.create(initial, grant(initial))))
            val art = Files.createDirectory(project.resolve("art sources"))
            val settings = project.resolve("settings.gradle.kts")
            val current = Files.readString(settings).trimEnd().replace("\n", "\r\n")
            val registered = current + "\r\ninclude(\":art\")\r\nproject(\":art\").projectDir = file(\"art sources\")"
            Files.writeString(settings, registered)

            val fixture =
                request("lighting").copy(
                    workspace = WorkspaceRef("gallery", project.toUri(), 1L),
                    parent = art.toUri(),
                    kind = "submodule",
                    parentModule = ":art",
                    starter = "default",
                )
            val plan = success(service.preview(fixture))
            val module = Path.of(success(service.create(plan, grant(plan))))
            assertEquals(art.resolve("lighting"), module)
            val model = Files.readString(module.resolve("build.gradle.kts"))
            assertTrue(model.contains("GradleBuildTargetRef(\":art:lighting\","))
            assertTrue(Files.isRegularFile(module.resolve("src/main/sarga/example/Main.sarga")))
            val updated = Files.readString(settings)
            assertTrue(updated.startsWith(registered))
            assertTrue(updated.endsWith("project(\":art:lighting\").projectDir = file(\"art sources/lighting\")\r\n"))
        }

    @Test
    fun reportsTheMissingInstallationWhenItCannotReadALegacyStarter() =
        useService { service ->
            val invalid = request("gallery").copy(sdk = root.resolve("missing-sdk").toString())
            val rejected = failure(service.preview(invalid))
            assertEquals("sdk.init", rejected.diagnostics.single().code)
            assertFalse(Files.exists(root.resolve("gallery")))
        }

    @Test
    fun refusesToRegisterAnotherModuleUnderAnExistingGradlePath() =
        useService { service ->
            val initial = success(service.preview(request("gallery")))
            val project = Path.of(success(service.create(initial, grant(initial))))
            val settings = project.resolve("settings.gradle.kts")
            val originalSettings = Files.readString(settings)
            val catalogue = project.resolve("gradle/libs.versions.toml")
            val originalCatalogue = Files.readString(catalogue)
            val projectUri = project.toUri()
            val workspace = WorkspaceRef("gallery", projectUri, 1)
            val module = request("lighting").copy(workspace = workspace, parent = projectUri, kind = "module")

            Files.delete(catalogue)
            assertTrue(
                failure(service.preview(module))
                    .diagnostics
                    .single()
                    .message
                    .contains("catalogue alias"),
            )
            Files.writeString(catalogue, "[plugins]\nscene = { id = \"org.example.scene\" }\n")
            assertTrue(
                failure(service.preview(module))
                    .diagnostics
                    .single()
                    .message
                    .contains("catalogue alias"),
            )
            Files.writeString(catalogue, originalCatalogue)

            for (registration in listOf("include(\":lighting\")", "include ':lighting'")) {
                val edited = "$originalSettings\n$registration\n"
                Files.writeString(settings, edited)
                assertTrue(
                    failure(service.preview(module))
                        .diagnostics
                        .single()
                        .message
                        .contains("already references module :lighting"),
                )
                assertEquals(edited, Files.readString(settings))
                assertFalse(Files.exists(project.resolve("lighting")))
            }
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
