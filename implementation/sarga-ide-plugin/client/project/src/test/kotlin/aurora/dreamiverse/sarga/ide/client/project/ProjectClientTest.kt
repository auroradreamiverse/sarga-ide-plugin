package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.project.model.ProjectModelService
import aurora.dreamiverse.sarga.ide.service.project.scaffolding.ScaffoldingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ProjectClientTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `opens the configured project dialect and rejects creation from a closed workspace`() {
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=java\n")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val client = ProjectClient(ProjectModelService(gradle, sdk, sdk), ScaffoldingService(sdk, gradle))
                val snapshot = (client.open(root.toUri()) as Result.Success).value
                assertEquals(SourceDialect.JAVA, snapshot.dialect)
                assertEquals(Result.Success(snapshot), client.current(snapshot.workspace))
                assertEquals(Result.Success(snapshot), client.open(root.resolve(".").toUri()))

                client.close(snapshot.workspace)
                val reopened = (client.open(root.toUri()) as Result.Success).value
                assertNotEquals(snapshot.workspace.id, reopened.workspace.id)
                val request =
                    ScaffoldRequest(
                        snapshot.workspace,
                        root.toUri(),
                        "art",
                        "module",
                        "sarga",
                        SourceDialect.JAVA,
                        null,
                        emptyList(),
                        emptySet(),
                        emptyList(),
                        true,
                    )
                val stale = client.preview(request) as Result.Failure
                assertEquals("project.stale", stale.diagnostics.single().code)
                assertFalse(Files.exists(root.resolve("art")))
            }
        }
    }

    @Test
    fun rejectsAnAlternateDialectForModuleDiscoveryAndPreview() {
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=java\n")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val client = ProjectClient(ProjectModelService(gradle, sdk, sdk), ScaffoldingService(sdk, gradle))
                val project = (client.open(root.toUri()) as Result.Success).value
                val query =
                    ScaffoldStarterQuery(project.workspace, root.toUri(), "module", "sarga", SourceDialect.KOTLIN)
                val discovery = client.starters(query) as Result.Failure
                assertEquals("project.scaffold-dialect", discovery.diagnostics.single().code)
                val module =
                    ScaffoldRequest(
                        query.workspace,
                        query.parent,
                        "art",
                        query.kind,
                        query.sdk,
                        query.dialect,
                        "empty",
                        emptyList(),
                        emptySet(),
                        emptyList(),
                        false,
                    )
                assertEquals(discovery, client.preview(module))
                assertFalse(Files.exists(root.resolve(module.name)))
            }
        }
    }
}
