package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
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
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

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
    fun importsTheReviewedStarterAndRejectsAnOldModulePlan() =
        useClient { client ->
            val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
            val preview = nativeProjectPlan(client, sdk)
            val review = checkNotNull(preview.review)
            val created = success(client.create(preview, grant(preview)))
            assertEquals(preview.destination, created)
            assertTrue(Files.isExecutable(Path.of(created).resolve("gradlew")))
            val opened = success(client.open(created))
            assertEquals(checkNotNull(review.selection).dialect, opened.dialect)
            val module =
                ScaffoldRequest(
                    opened.workspace,
                    created,
                    "art",
                    "module",
                    sdk,
                    opened.dialect,
                    "empty",
                    emptyList(),
                    emptySet(),
                    emptyList(),
                    false,
                )
            val oldPlan = success(client.preview(module))
            val approval = ActionGrant(opened.workspace, "gradle.import", true, "", "approved")
            val operation = client.refresh(opened.workspace, approval)
            val events = operation.events().use { it.toList() }
            val imported = success(checkNotNull(events.last().terminal))
            assertEquals(opened.workspace.revision + 1, imported.workspace.revision)
            assertEquals(
                review.registrations
                    .single()
                    .targetIds
                    .toSet(),
                imported.targets.map { ":${it.ref.target}" }.toSet(),
            )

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

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    @EnabledOnOs(OS.MAC, architectures = ["aarch64"])
    fun honorsTheReviewedUnrealStarterPrerequisitesAndImportsItsRegistrations() =
        useClient { client ->
            val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
            val parent = success(client.open(root.toUri()))
            val query = ScaffoldStarterQuery(parent.workspace, root.toUri(), "project", sdk, SourceDialect.KOTLIN)
            val starter = success(client.starters(query)).single { it.id == "unreal-game" }
            val desktop = starter.gameCombinations.single { it.selection.combinationId == "desktop" }
            val request =
                ScaffoldRequest(
                    parent.workspace,
                    root.toUri(),
                    "course-studio",
                    "project",
                    sdk,
                    SourceDialect.KOTLIN,
                    null,
                    emptyList(),
                    emptySet(),
                    emptyList(),
                    true,
                    selectedStarter = starter,
                    gameSelection = desktop.selection,
                )
            val result = client.preview(request)
            val prerequisites = starter.prerequisites.ifEmpty { desktop.prerequisites }
            if (prerequisites.isNotEmpty()) {
                val unavailable = result as Result.Failure
                assertEquals(prerequisites, unavailable.diagnostics)
                assertFalse(Files.exists(root.resolve("course-studio")))
                return@useClient
            }
            val preview = success(result)
            val review = checkNotNull(preview.review)
            assertEquals(desktop.selection, review.selection?.gameSelection)
            assertFalse(Files.exists(Path.of(preview.destination)))
            val created = success(client.create(preview, grant(preview)))
            for (file in review.files) {
                val bytes = Files.readAllBytes(Path.of(file.path))
                val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                assertEquals(file.after.digest, digest)
            }

            val opened = success(client.open(created))
            val approval = ActionGrant(opened.workspace, "gradle.import", true, "", "approved")
            val events = client.refresh(opened.workspace, approval).events().use { it.toList() }
            val imported = success(checkNotNull(events.last().terminal))
            val refs = imported.targets.map { it.ref }.associateBy { "${it.module.trimEnd(':')}:${it.target}" }
            assertEquals(review.registrations.flatMap { it.targetIds }.toSet(), refs.keys)
            val gameTargets = review.registrations.flatMap { it.gameTargets }
            assertEquals(
                setOf("editor", "client", "dedicatedServer", "content"),
                gameTargets.map { it.target.role }.toSet(),
            )
            for (target in gameTargets) {
                assertEquals(target, success(client.select(refs.getValue(target.target.targetId))).gameTarget)
            }
        }

    private fun nativeProjectPlan(
        client: ProjectClient,
        sdk: String,
    ): ScaffoldPlan {
        val parent = success(client.open(root.toUri()))
        val query =
            ScaffoldStarterQuery(parent.workspace, root.toUri(), "project", sdk, SourceDialect.KOTLIN, listOf(":main"))
        val starter = success(client.starters(query)).single { it.id == "model-test" }
        val toolchain = checkNotNull(starter.toolchain)
        val request =
            ScaffoldRequest(
                parent.workspace,
                root.toUri(),
                "gallery",
                "project",
                sdk,
                SourceDialect.KOTLIN,
                null,
                emptyList(),
                emptySet(),
                emptyList(),
                true,
                selectedStarter = starter,
            )
        val preview = success(client.preview(request))
        val review = checkNotNull(preview.review)
        val reviewed = checkNotNull(review.selection)
        assertEquals(starter, reviewed.starter)
        assertEquals(SourceDialect.KOTLIN, reviewed.dialect)
        assertEquals(listOf(":main", ":smoke"), review.registrations.single().targetIds)
        val staleToolchain = toolchain.copy(releaseDigest = "0".repeat(toolchain.releaseDigest.length))
        val changed =
            preview.copy(
                review = review.copy(selection = reviewed.copy(starter = starter.copy(toolchain = staleToolchain))),
            )
        val rejected = client.create(changed, grant(preview)) as Result.Failure
        assertEquals("sdk.project-review", rejected.diagnostics.single().code)
        assertFalse(Files.exists(Path.of(preview.destination)))
        return preview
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
