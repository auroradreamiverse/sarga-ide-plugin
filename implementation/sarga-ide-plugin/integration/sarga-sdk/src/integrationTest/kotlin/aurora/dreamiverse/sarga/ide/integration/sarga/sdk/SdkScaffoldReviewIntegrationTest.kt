package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkScaffoldAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkScaffoldReviewIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsSiblingModulePlansSeparateWhenTheFirstOneChangesTheWorkspace() {
        SargaSdkAdapter().use { adapter ->
            val scaffolding = adapter.nativeScaffolding
            val project = reviewed(scaffolding, sdkModelStarterRequest(root))
            val created = Path.of(courseValue(scaffolding.apply(project, approve(project)))).toRealPath()
            val module =
                sdkModelStarterRequest(root).copy(
                    workspace = WorkspaceRef("reviewed-gallery", created.toUri(), 1),
                    parent = created.toUri(),
                    kind = "module",
                )
            val lighting = reviewed(scaffolding, module.copy(name = "lighting"))
            val materials = reviewed(scaffolding, module.copy(name = "materials"))
            val declined = scaffolding.apply(lighting, approve(lighting).copy(trusted = false)) as Result.Failure
            assertEquals("sdk.project-review", declined.diagnostics.single().code)
            assertFalse(Files.exists(Path.of(lighting.destination)))
            assertEquals(lighting.destination, courseValue(scaffolding.apply(lighting, approve(lighting))))
            val settings = created.resolve("settings.gradle.kts")
            val afterLighting = Files.readString(settings)
            assertTrue(afterLighting.contains("include(\":lighting\")"))
            val stale = scaffolding.apply(materials, approve(materials)) as Result.Failure
            assertTrue(stale.diagnostics.single().code in setOf("STALE_PROJECT_PLAN", "STALE_SELECTION"))
            assertFalse(Files.exists(Path.of(materials.destination)))
            assertEquals(afterLighting, Files.readString(settings))

            val refreshed = reviewed(scaffolding, module.copy(name = "materials"))
            assertEquals(refreshed.destination, courseValue(scaffolding.apply(refreshed, approve(refreshed))))
            val registration = checkNotNull(refreshed.review).registrations.single()
            assertEquals(":materials", registration.moduleId)
            assertEquals(listOf(":materials:main", ":materials:smoke"), registration.targetIds)
            assertTrue(Files.readString(settings).contains("include(\":materials\")"))
        }
    }

    @Test
    fun keepsAConflictingProjectDirectoryAndItsContentsUntouched() {
        val selected = sdkModelStarterRequest(root).copy(name = "occupied")
        val directory = Files.createDirectory(root.resolve(selected.name))
        val source = Files.writeString(directory.resolve("artist-notes.txt"), "Keep the reviewed lighting settings.")
        SargaSdkAdapter().use { adapter ->
            val scaffolding = adapter.nativeScaffolding
            val conflict = reviewed(scaffolding, selected)
            assertEquals("DESTINATION_EXISTS", conflict.diagnostics.single().code)
            val refused = scaffolding.apply(conflict, approve(conflict)) as Result.Failure
            assertEquals("sdk.project-review", refused.diagnostics.single().code)
            assertEquals("Keep the reviewed lighting settings.", Files.readString(source))
            assertFalse(Files.exists(directory.resolve("build.gradle.kts")))
        }
    }

    private fun reviewed(
        scaffolding: SdkScaffoldAccess,
        request: ScaffoldRequest,
    ): ScaffoldPlan {
        val query = ScaffoldStarterQuery(request.workspace, request.parent, request.kind, request.sdk, request.dialect)
        val starter = courseValue(scaffolding.starters(query)).single { it.id == "model-test" }
        return courseValue(scaffolding.preview(request.copy(selectedStarter = starter)))
    }

    private fun approve(plan: ScaffoldPlan) =
        ActionGrant(plan.workspace, "project.create", true, plan.fingerprint, "reviewed SDK project")
}
