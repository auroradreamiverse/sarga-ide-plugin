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
            val declarations = created.resolve("sarga.project.json")
            Files.writeString(
                declarations,
                """
                {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],
                 "targets":[{"id":":main","kind":"MODEL","providerClass":"example.MainModel"},
                            {"id":":smoke","kind":"TEST","testMainClass":"example.SmokeKt"}]}
                """.trimIndent(),
            )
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

            val child = module.copy(kind = "submodule", name = "review", parentModule = ":materials")
            val nested = reviewed(scaffolding, child)
            val nestedPath = Path.of(refreshed.destination).resolve("review")
            assertEquals(nestedPath.toUri(), nested.destination)
            assertFalse(Files.exists(nestedPath))
            val nestedRegistration = checkNotNull(nested.review).registrations.single()
            assertEquals(":materials:review", nestedRegistration.moduleId)
            assertEquals(listOf(":materials:review:main", ":materials:review:smoke"), nestedRegistration.targetIds)
            assertEquals(nested.destination, courseValue(scaffolding.apply(nested, approve(nested))))
            assertTrue(Files.isRegularFile(nestedPath.resolve("build.gradle.kts")))
            assertTrue(Files.readString(settings).contains("include(\":materials:review\")"))
            assertTrue(Files.readString(declarations).contains(":materials:review:smoke"))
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

    @Test
    fun closesOnlyTheOriginalWorkspacePlanAndSupportsAFreshReview() {
        val firstRoot = Files.createDirectory(root.resolve("first-gallery"))
        val secondRoot = Files.createDirectory(root.resolve("second-gallery"))
        val first = sdkModelStarterRequest(firstRoot)
        val second = sdkModelStarterRequest(secondRoot)
        SargaSdkAdapter().use { adapter ->
            val scaffolding = adapter.nativeScaffolding
            val expired = reviewed(scaffolding, first)
            val intact = reviewed(scaffolding, second)
            adapter.close(first.workspace)
            val refused = scaffolding.apply(expired, approve(expired)) as Result.Failure
            assertEquals("sdk.project-review", refused.diagnostics.single().code)
            assertFalse(Files.exists(Path.of(expired.destination)))

            assertEquals(intact.destination, courseValue(scaffolding.apply(intact, approve(intact))))
            val refreshed = reviewed(scaffolding, first)
            assertEquals(refreshed.destination, courseValue(scaffolding.apply(refreshed, approve(refreshed))))
            assertTrue(Files.isRegularFile(Path.of(refreshed.destination).resolve("build.gradle.kts")))
        }
    }

    @Test
    fun refusesChangedApprovalWithoutConsumingTheReviewedProject() {
        val request = sdkModelStarterRequest(root)
        SargaSdkAdapter().use { adapter ->
            val scaffolding = adapter.nativeScaffolding
            val plan = reviewed(scaffolding, request)
            val approval = approve(plan)
            for (invalid in listOf(
                approval.copy(workspace = request.workspace.copy(revision = request.workspace.revision + 1)),
                approval.copy(action = "project.preview"),
                approval.copy(confirmation = ""),
                approval.copy(selectionFingerprint = "another-preview"),
            )) {
                val failure = scaffolding.apply(plan, invalid) as Result.Failure
                assertEquals(
                    "Approve this exact native project plan before applying it.",
                    failure.diagnostics.single().message,
                )
                assertFalse(Files.exists(Path.of(plan.destination)))
            }
            assertEquals(plan.destination, courseValue(scaffolding.apply(plan, approval)))
            val repeated = scaffolding.apply(plan, approval) as Result.Failure
            assertEquals("sdk.project-review", repeated.diagnostics.single().code)
            assertTrue(Files.isRegularFile(Path.of(plan.destination).resolve("settings.gradle.kts")))
        }
    }

    @Test
    fun refusesAnOutOfWorkspaceParentAndAStarterFromAnOldCatalogue() {
        val project = Files.createDirectory(root.resolve("workspace"))
        val unrelated = Files.createDirectory(root.resolve("unrelated"))
        val request = sdkModelStarterRequest(project)
        SargaSdkAdapter().use { adapter ->
            val scaffolding = adapter.nativeScaffolding
            val query =
                ScaffoldStarterQuery(request.workspace, request.parent, request.kind, request.sdk, request.dialect)
            val other = scaffolding.starters(query.copy(parent = unrelated.toUri())) as Result.Failure
            assertEquals("Select a parent inside the open workspace.", other.diagnostics.single().message)

            val offered = courseValue(scaffolding.starters(query)).single { it.id == "model-test" }
            val stale = offered.copy(revision = offered.revision + 1)
            val invalid = scaffolding.preview(request.copy(selectedStarter = stale)) as Result.Failure
            assertEquals("sdk.starter-stale", invalid.diagnostics.single().code)
            assertFalse(Files.exists(project.resolve(request.name)))
            assertFalse(Files.exists(unrelated.resolve(request.name)))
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
