package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.project.model.ProjectModelService
import aurora.dreamiverse.sarga.ide.service.project.scaffolding.ScaffoldingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class ProjectClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun appliesOnlyTheApprovedLocalProjectReviewWithoutAnImportedWorkspace() =
        useClient { client ->
            val catalogue = success(client.projectTypes)
            val type = catalogue.projectTypes.single { it.id == "animation" }
            val layout = type.layouts.single { it.id == "product-animation" }
            val selection =
                ScaffoldProjectSelection(
                    catalogue.revision,
                    type.id,
                    layout.id,
                    "Lotus Practice",
                    root.toUri(),
                    "java",
                    layout.folderFields.associate { it.id to it.suggestedName },
                )
            val plan = success(client.reviewProject(selection))
            val changed = selection.copy(projectName = "Other Product")
            val stale =
                assertInstanceOf(
                    Result.Failure::class.java,
                    client.createProject(ScaffoldProjectApproval(changed, plan.revision)),
                )
            assertEquals("scaffold.create", stale.diagnostics.single().code)
            assertFalse(Files.exists(Path.of(plan.destination)))
            assertFalse(Files.exists(root.resolve(changed.projectName)))

            val created = success(client.createProject(ScaffoldProjectApproval(selection, plan.revision)))
            assertEquals(plan.destination, created)
            val project = Path.of(created)
            assertTrue(Files.isRegularFile(project.resolve("sarga.project.json")))
            assertTrue(Files.isDirectory(project.resolve("schema-support/src/main/sarga")))
            assertFalse(Files.exists(project.resolve(".gradle")))
        }
}

internal fun useClient(run: (ProjectClient) -> Unit) {
    GradleAdapter().use { gradle ->
        SargaSdkAdapter().use { sdk ->
            run(ProjectClient(ProjectModelService(gradle, sdk, sdk), ScaffoldingService()))
        }
    }
}

internal fun <T> success(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
