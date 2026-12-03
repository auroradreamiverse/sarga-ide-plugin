package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.project.model.ProjectModelService
import aurora.dreamiverse.sarga.ide.service.project.scaffolding.ScaffoldingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class ProjectClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `previews and creates a Java project without importing a Gradle workspace`() = useClient { client ->
        val parent = success(client.open(root.toUri()))
        val request = ScaffoldRequest(
            parent.workspace, root.toUri(), "studio", "project", System.getenv("SARGA_SDK_EXECUTABLE"), SourceDialect.JAVA,
            "empty", emptyList(), emptySet(), emptyList(), false,
        )
        val preview = success(client.preview(request))
        val created = Path.of(preview.destination)
        assertFalse(Files.exists(created))
        val rejected = client.create(preview, grant(preview).copy(trusted = false)) as Result.Failure
        assertEquals("scaffold.create", rejected.diagnostics.single().code)
        assertFalse(Files.exists(created))

        assertEquals(preview.destination, success(client.create(preview, grant(preview))))
        assertTrue(Files.isRegularFile(created.resolve("settings.gradle.kts")))
        val opened = success(client.open(preview.destination))
        assertEquals(SourceDialect.JAVA, opened.dialect)
        assertTrue(opened.targets.isEmpty())
        assertEquals(0L, opened.workspace.revision)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun `imports the installed SDK starter and binds a source target to the new revision`() = useClient { client ->
        val parent = success(client.open(root.toUri()))
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        val request = ScaffoldRequest(
            parent.workspace, root.toUri(), "gallery", "project", sdk, SourceDialect.KOTLIN,
            "default", emptyList(), emptySet(), emptyList(), true,
        )
        val preview = success(client.preview(request))
        val created = success(client.create(preview, grant(preview)))
        val opened = success(client.open(created))
        val module = request.copy(workspace = opened.workspace, parent = created, name = "art", kind = "module", starter = "empty")
        val oldPlan = success(client.preview(module))
        val approval = ActionGrant(opened.workspace, "gradle.import", true, "", "approved")
        val operation = client.refresh(opened.workspace, approval)
        val events = operation.events().use { it.toList() }
        val imported = success(checkNotNull(events.last().terminal))
        assertEquals(opened.workspace.revision + 1, imported.workspace.revision)

        val source = Path.of(created).resolve("src/main/sarga/example/Main.sarga").toUri()
        val choices = success(client.forSource(imported.workspace, source))
        val selected = success(client.select(choices.single().ref))
        assertEquals("main", selected.ref.target)
        assertTrue("gradle" in selected.capabilities.available)
        assertTrue("compile" in selected.capabilities.available)
        assertEquals(selected.ref, success(client.current(imported.workspace)).active)
        val stale = client.create(oldPlan, grant(oldPlan)) as Result.Failure
        assertEquals("project.stale", stale.diagnostics.single().code)
        assertFalse(Files.exists(Path.of(oldPlan.destination)))
    }

    private fun useClient(run: (ProjectClient) -> Unit) {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                run(ProjectClient(ProjectModelService(gradle, sdk, sdk), ScaffoldingService(sdk, gradle)))
            }
        }
    }

    private fun grant(plan: ScaffoldPlan) =
        ActionGrant(plan.workspace, "project.create", true, plan.fingerprint, "approved")

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
