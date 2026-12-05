package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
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
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
class NativeScaffoldingIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Nested
    inner class StarterSelection {
        @Test
        fun rejectsEditsToTheOptionsOfferedByTheInstalledStarter() {
            withService { service ->
                val query = query(root, "project")
                val starter = value(service.starters(query)).single { it.id == "model-test" }
                val requested = request(query, "render-gallery", null, starter)
                val selections =
                    listOf(
                        requested.copy(name = "../outside") to "directory name",
                        requested.copy(modules = listOf("animation")) to "options offered by the SDK starter",
                        requested.copy(capabilities = setOf("unreal")) to "options offered by the SDK starter",
                        requested.copy(targets = listOf("invented")) to "options offered by the SDK starter",
                        requested.copy(parentModule = ":animation") to "verified wrapper",
                        requested.copy(selectedStarter = starter.copy(wrapperMode = "preserve")) to "verified wrapper",
                        requested.copy(kind = "pipeline") to "Unknown scaffold kind",
                    )
                for ((selection, reason) in selections) {
                    rejectPreview(service.preview(selection), reason)
                }
                val plan = value(service.preview(requested.copy(targets = starter.targetIds)))
                assertEquals(starter, checkNotNull(plan.review).selection?.starter)
                assertFalse(Files.exists(Path.of(plan.destination)))
            }
        }

        @Test
        fun rejectsAnUnavailableNativeParentAndRespectsTheProjectDialect() {
            withService { service ->
                val plan = preview(service, query(root, "project"), "render-gallery")
                val project = Path.of(value(service.create(plan, approve(plan))))
                val query = query(project, "module")
                val starter = value(service.starters(query)).single { it.id == "model-test" }
                val module = request(query, "lighting", null, starter)
                val child = module.copy(kind = "submodule", parentModule = ":missing")
                rejectPreview(service.preview(child), "offered parent module")
                val wrongWrapper = module.copy(selectedStarter = starter.copy(wrapperMode = "verified"))
                rejectPreview(service.preview(wrongWrapper), "preserve the project's wrapper")

                val properties = project.resolve("gradle.properties")
                val previous = Files.readString(properties)
                Files.writeString(properties, "$previous\nsarga.dialect=java\n")
                rejectPreview(service.preview(module), "inherit the project's Sarga dialect")
                assertFalse(Files.exists(project.resolve("lighting")))
            }
        }

        @Test
        fun honorsTheReviewedUnrealDesktopCombinationAndItsPrerequisites() {
            withService { service ->
                val query = query(root, "project")
                val starter = value(service.starters(query)).single { it.id == "unreal-game" }
                val desktop = starter.gameCombinations.single { it.selection.combinationId == "desktop" }
                val selection = desktop.selection
                val request = request(query, "course-studio", null, starter).copy(gameSelection = selection)
                val stale = request.copy(gameSelection = selection.copy(engineBaseline = "different-baseline"))
                val rejected = assertInstanceOf(Result.Failure::class.java, service.preview(stale))
                assertEquals("sdk.starter-game-selection", rejected.diagnostics.single().code)

                val result = service.preview(request)
                val prerequisites = starter.prerequisites.ifEmpty { desktop.prerequisites }
                if (prerequisites.isNotEmpty()) {
                    val unavailable = assertInstanceOf(Result.Failure::class.java, result)
                    assertEquals(prerequisites, unavailable.diagnostics)
                    assertFalse(Files.exists(root.resolve("course-studio")))
                    return@withService
                }

                val plan = value(result)
                val review = checkNotNull(plan.review)
                assertEquals(selection, review.selection?.gameSelection)
                val gameTargets = review.registrations.flatMap { it.gameTargets }
                assertEquals(
                    setOf("editor", "client", "dedicatedServer", "content"),
                    gameTargets.map { it.target.role }.toSet(),
                )
                assertTrue(gameTargets.all { it.engineBaseline == selection.engineBaseline })
                assertTrue(review.registrations.any { it.moduleId == ":gameplay" })
                assertFalse(Files.exists(Path.of(plan.destination)))
                assertEquals(plan.destination, value(service.create(plan, approve(plan))))
                assertWritten(review)
            }
        }

        private fun rejectPreview(
            result: Result<ScaffoldPlan>,
            reason: String,
        ) {
            val failure = assertInstanceOf(Result.Failure::class.java, result)
            assertEquals("scaffold.preview", failure.diagnostics.single().code)
            val diagnostic = failure.diagnostics.single()
            assertTrue(diagnostic.message.contains(reason), diagnostic.message)
        }
    }

    @Test
    fun createsTheReviewedSdkProjectWithExactlyTheAdvertisedFiles() {
        withService { service ->
            val plan = preview(service, query(root, "project"), "render-gallery")
            val review = checkNotNull(plan.review)
            assertEquals(listOf(":main", ":smoke"), review.registrations.single().targetIds)
            val destination = Path.of(plan.destination)
            assertFalse(Files.exists(destination))
            val changed = plan.copy(review = review.copy(files = review.files.dropLast(1)))
            assertInstanceOf(Result.Failure::class.java, service.create(changed, approve(plan)))
            assertInstanceOf(Result.Failure::class.java, service.create(plan, approve(plan).copy(trusted = false)))
            assertFalse(Files.exists(destination))

            assertEquals(plan.destination, value(service.create(plan, approve(plan))))
            assertTrue(Files.isExecutable(destination.resolve("gradlew")))
            assertWritten(review)
            assertInstanceOf(Result.Failure::class.java, service.create(plan, approve(plan)))
        }
    }

    @Test
    fun rejectsStaleModuleChangesAndPublishesOnlyTheNextReviewedPlan() {
        withService { service ->
            val project = preview(service, query(root, "project"), "render-gallery")
            val directory = Path.of(value(service.create(project, approve(project))))
            val query = query(directory, "module")
            val original = preview(service, query, "lighting")
            val settings = directory.resolve("settings.gradle.kts")
            val edited = Files.readString(settings) + "\n// Artist workspace settings\n"
            Files.writeString(settings, edited)
            val stale = assertInstanceOf(Result.Failure::class.java, service.create(original, approve(original)))
            assertEquals("STALE_PROJECT_PLAN", stale.diagnostics.single().code)
            assertEquals(edited, Files.readString(settings))
            assertFalse(Files.exists(Path.of(original.destination)))

            val refreshed = preview(service, query, "lighting")
            assertEquals(refreshed.destination, value(service.create(refreshed, approve(refreshed))))
            assertWritten(checkNotNull(refreshed.review))
            assertTrue(Files.readString(settings).contains("include(\":lighting\")"))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun registersALotusRingSubmoduleAndItsTargetsInBothManifests() {
        val source = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT")))
        val workspace = Files.createDirectory(root.resolve("lotus")).toRealPath()
        copyProject(source, workspace)
        withService { service ->
            val plan = preview(service, query(workspace, "submodule"), "lighting-review", ":lotus-ring")
            val review = checkNotNull(plan.review)
            val registration = review.registrations.single()
            assertEquals(":lotus-ring:lighting-review", registration.moduleId)
            assertEquals(
                listOf(":lotus-ring:lighting-review:main", ":lotus-ring:lighting-review:smoke"),
                registration.targetIds,
            )
            assertEquals(
                workspace.resolve("lotus-ring/lighting-review"),
                Path.of(value(service.create(plan, approve(plan)))),
            )
            assertWritten(review)
            val updated =
                review.files
                    .filter { it.before != null }
                    .map { Path.of(it.path).fileName.toString() }
                    .toSet()
            assertEquals(setOf("settings.gradle.kts", "sarga.project.json"), updated)
        }
    }

    @Test
    fun keepsStarterDiscoveryFiltersSeparateFromTheReviewedProjectRegistrations() {
        withService { service ->
            val query = query(root, "project").copy(targetIds = listOf(":main"))
            val offered = value(service.starters(query)).single { it.id == "model-test" }
            val toolchain = checkNotNull(offered.toolchain)
            assertEquals(listOf(":main"), offered.targetFilter)
            assertEquals(listOf(":main"), offered.targetIds)
            assertFalse(offered.catalogueRevision.isNullOrBlank())
            assertTrue(toolchain.sdkRevision.isNotBlank())
            assertTrue(toolchain.gradleVersion.isNotBlank())
            assertEquals(offered, value(service.starters(query)).single { it.id == offered.id })
            val missing = query.copy(targetIds = listOf(":missing-native-starter-target"))
            assertTrue(value(service.starters(missing)).isEmpty())

            val request = request(query, "verified-gallery", null, offered)
            val stale = request.copy(selectedStarter = offered.copy(catalogueRevision = "previous-sdk-release"))
            val rejection = assertInstanceOf(Result.Failure::class.java, service.preview(stale))
            assertEquals("sdk.starter-stale", rejection.diagnostics.single().code)
            assertFalse(Files.exists(root.resolve("verified-gallery")))

            val plan = value(service.preview(request))
            val review = checkNotNull(plan.review)
            assertEquals(listOf(":main", ":smoke"), review.registrations.single().targetIds)
            assertEquals(plan.destination, value(service.create(plan, approve(plan))))
            assertWritten(review)
        }
    }

    private fun preview(
        service: ScaffoldingService,
        query: ScaffoldStarterQuery,
        name: String,
        parentModule: String? = null,
    ): ScaffoldPlan {
        val offered = value(service.starters(query)).single { it.id == "model-test" }
        return value(
            service.preview(request(query, name, parentModule, offered)),
        ).also { assertTrue(it.diagnostics.isEmpty()) }
    }

    private fun copyProject(
        source: Path,
        destination: Path,
    ) {
        Files.walk(source).use { paths ->
            paths
                .filter { file -> source.relativize(file).none { it.toString() in copiedExcludedDirectories } }
                .filter(Files::isRegularFile)
                .forEach { file ->
                    val target = destination.resolve(source.relativize(file))
                    Files.createDirectories(target.parent)
                    Files.copy(file, target, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
                }
        }
    }

    private fun assertWritten(review: ScaffoldReview) {
        for (file in review.files) {
            val content = Files.readAllBytes(Path.of(file.path))
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
            assertEquals(file.after.digest, digest)
        }
    }

    private fun query(
        workspace: Path,
        kind: String,
    ): ScaffoldStarterQuery {
        val canonical = workspace.toRealPath().toUri()
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return ScaffoldStarterQuery(WorkspaceRef("review", canonical, 1), canonical, kind, sdk, SourceDialect.KOTLIN)
    }

    private fun approve(plan: ScaffoldPlan): ActionGrant =
        ActionGrant(plan.workspace, "project.create", true, plan.fingerprint, "approved")

    private fun withService(run: (ScaffoldingService) -> Unit) {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk -> run(ScaffoldingService(sdk, gradle)) }
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        val copiedExcludedDirectories = setOf(".git", ".gradle", ".sarga", ".sarga-local", "build")
    }
}

private fun request(
    query: ScaffoldStarterQuery,
    name: String,
    parentModule: String?,
    offered: ScaffoldStarter,
): ScaffoldRequest =
    ScaffoldRequest(
        query.workspace,
        query.parent,
        name,
        query.kind,
        query.sdk,
        query.dialect,
        null,
        emptyList(),
        emptySet(),
        emptyList(),
        query.kind == "project",
        parentModule,
        offered,
    )
