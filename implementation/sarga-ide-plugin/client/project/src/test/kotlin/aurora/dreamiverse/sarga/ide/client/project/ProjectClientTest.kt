package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.project.model.ProjectModelService
import aurora.dreamiverse.sarga.ide.service.project.scaffolding.ScaffoldingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ProjectClientTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `opens the configured project dialect and creates a fresh workspace identity after close`() {
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=java\n")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val client = ProjectClient(ProjectModelService(gradle, sdk, sdk), ScaffoldingService())
                val snapshot = (client.open(root.toUri()) as Result.Success).value
                assertEquals(SourceDialect.JAVA, snapshot.dialect)
                assertEquals(Result.Success(snapshot), client.current(snapshot.workspace))
                assertEquals(Result.Success(snapshot), client.open(root.resolve(".").toUri()))

                client.close(snapshot.workspace)
                val reopened = (client.open(root.toUri()) as Result.Success).value
                assertNotEquals(snapshot.workspace.id, reopened.workspace.id)
                assertEquals(
                    "project.stale",
                    (client.current(snapshot.workspace) as Result.Failure).diagnostics.single().code,
                )
            }
        }
    }
}
