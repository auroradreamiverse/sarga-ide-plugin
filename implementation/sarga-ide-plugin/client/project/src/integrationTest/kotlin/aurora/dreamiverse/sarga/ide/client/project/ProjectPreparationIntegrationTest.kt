package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.InstalledSdkInputs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
class ProjectPreparationIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preparesTheInitiatingTargetAndRetainsTheExistingSelection() =
        useClient { client ->
            val location = createPublishedProject()
            val opened = success(client.open(location.toUri()))
            val target = opened.targets.single { it.ref.target == "main" }.ref
            val smoke = opened.targets.single { it.ref.target == "smoke" }.ref
            val review = preparationGrant(target)
            success(client.select(smoke))

            assertEquals(location.resolve("boards").toUri(), opened.declaredModules[":boards"])
            assertTrue(opened.targets.none { it.ref.module == ":boards" })
            assertEquals("project.unapproved", failure(client.prepare(smoke, review)))
            val deniedGrants =
                listOf(
                    review.copy(trusted = false),
                    review.copy(action = "scaffold.apply"),
                    review.copy(workspace = review.workspace.copy(revision = review.workspace.revision + 1)),
                    review.copy(confirmation = " "),
                )
            for (denied in deniedGrants) {
                val rejected = client.prepare(target, denied)
                assertEquals(Result.Success(Unit), rejected.cancel())
                assertEquals("project.unapproved", failure(rejected))
            }
            val unknown = target.copy(target = "unknown")
            assertEquals("project.target", failure(client.prepare(unknown, preparationGrant(unknown))))
            assertFalse(Files.exists(location.resolve(".gradle")))
            assertEquals(opened.workspace, success(client.current(opened.workspace)).workspace)

            val operation = client.prepare(target, review)
            val events = operation.events().use { it.toList() }
            assertTrue(events.all { it.operationId == operation.id })
            assertTrue(events.any { it.phase == OperationPhase.RUNNING })
            val prepared = success(checkNotNull(events.last().terminal))
            val selected = success(prepared.target)
            assertEquals(target.target, selected.ref.target)
            assertEquals(target.module, selected.ref.module)
            assertEquals(opened.workspace.revision + 1, selected.ref.workspace.revision)
            assertEquals(selected.ref.workspace, prepared.project.workspace)
            assertEquals("smoke", prepared.project.active?.target)
            assertTrue("gradle" in selected.capabilities.available)
            assertEquals(opened.declaredModules, prepared.project.declaredModules)
            assertFalse(Files.exists(location.resolve("build/sarga/targets/main/compiled/code.jar")))
            assertEquals("project.stale", failure(client.prepare(target, review)))
            assertEquals(events, operation.events().use { it.toList() })
        }

    @Test
    fun reportsThePublishedProjectWhenGradleCannotPrepareTheSelectedTarget() =
        useClient { client ->
            val location = createPublishedProject()
            val opened = success(client.open(location.toUri()))
            val selected = opened.targets.single { it.ref.target == "sdk-only" }.ref
            val operation = client.prepare(selected, preparationGrant(selected))
            val events = operation.events().use { it.toList() }

            val prepared = success(checkNotNull(events.last().terminal))
            assertEquals("project.prepared-target", (prepared.target as Result.Failure).diagnostics.single().code)
            assertEquals(opened.workspace.revision + 1, prepared.project.workspace.revision)
            assertEquals(prepared.project, success(client.current(prepared.project.workspace)))
            val main = prepared.project.targets.single { it.ref.target == "main" }
            assertTrue("gradle" in main.capabilities.available)
            assertFalse(Files.exists(location.resolve("build/sarga/targets/sdk-only")))
        }

    private fun createPublishedProject(): Path {
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val project = Files.createDirectory(root.resolve("gallery")).toRealPath()
        InstalledSdkInputs(
            sdk,
        ).copyModelProject(project, Path.of("../../../gradle/wrapper/gradle-wrapper.properties"))
        Files.createDirectory(project.resolve("boards"))
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""},{"projectPath":":boards","directory":"boards"}],
              "targets": [
                {"id":":main","kind":"MODEL","providerClass":"example.MainModel"},
                {"id":":smoke","kind":"TEST","testMainClass":"example.SmokeKt"},
                {"id":":sdk-only","kind":"MODEL","providerClass":"example.MainModel"}
              ]
            }
            """.trimIndent(),
        )
        return project
    }

    private fun preparationGrant(target: TargetRef): ActionGrant =
        ActionGrant(
            target.workspace,
            ProjectClientApi.PREPARE_ACTION,
            true,
            ProjectClientApi.preparationFingerprint(target),
            "Prepare the selected Sarga target",
        )

    private fun failure(operation: Operation<*>): String =
        operation.events().use { (it.toList().last().terminal as Result.Failure).diagnostics.single().code }
}
