package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkLaunchSelectionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun cancellationDuringArchiveStagingPreventsNativeLaunchAndRemovesTheStagedBuild() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val archive = largeSdkWrapperArchive(project.root, target)
        val request = sdkLocalLaunchRequest(target).copy(build = archive)

        SargaSdkAdapter().use { adapter ->
            val plan = value(adapter.resolve(request))
            val operation = adapter.launch(plan, request.grant)
            val liveRun = project.root.resolve("build/sarga/ide/runs/${operation.id}")
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(SDK_CONCURRENT_TEST_TIMEOUT_SECONDS)) {
                    while (Files.notExists(liveRun.resolve("selected.jar"))) Thread.sleep(SDK_FILE_POLL_MILLIS)
                    assertEquals(Result.Success(Unit), operation.cancel())
                    val events = operation.events().use { it.toList() }
                    assertEquals(OperationPhase.CANCELLED, events.last().phase)
                    assertEquals("sdk.cancelled", (events.last().terminal as Result.Failure).diagnostics.single().code)
                    assertTrue(events.none { it.stage == "process-started" })
                    assertTrue(Files.notExists(liveRun))
                    assertEquals(archive.identity, sdkFixtureDigest(Path.of(archive.uri)))
                }
            } finally {
                operation.cancel()
            }
        }
    }

    @Test
    fun exposesLocalRunPrerequisitesAndRejectsUnsupportedSelections() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val selected = sdkLocalLaunchRequest(target)
        SargaSdkAdapter().use { adapter ->
            val run = value(adapter.bind(target)).run
            val plan = value(run.resolve(selected))
            assertEquals("local", plan.destination.id)
            assertEquals("sdk.run-build-required", plan.prerequisites.single().code)
            assertEquals("info", plan.prerequisites.single().severity)
            rejected(run.launch(plan, selected.grant), "sdk.run-selection")

            val other = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            assertEquals("sdk.unsupported", failure(run.destinations(other)))
            val unsupported =
                listOf(
                    selected.copy(target = other),
                    selected.copy(destinationId = "emulator"),
                    selected.copy(debug = true),
                    selected.copy(map = "gallery"),
                    selected.copy(entry = "preview"),
                    selected.copy(arguments = listOf("--preview")),
                    selected.copy(roles = listOf("client", "server")),
                    selected.copy(roles = listOf(" ")),
                    selected.copy(variant = "review"),
                )
            for (selection in unsupported) {
                assertEquals("sdk.unsupported", failure(run.resolve(selection)))
            }
        }
    }

    @Test
    fun requiresAnExactReviewedPlanAndCurrentArchiveBeforeStartingAProcess() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val archive = sdkStarterWrapperArchive(project.root, target)
        val request = sdkLocalLaunchRequest(target).copy(build = archive)
        val grant = request.grant
        SargaSdkAdapter().use { adapter ->
            val run = value(adapter.bind(target)).run
            val plan = value(run.resolve(request))
            assertEquals(archive, plan.resolvedBuild)
            rejected(run.launch(plan, grant.copy(confirmation = "renewed")), "sdk.unapproved")
            val invalidApprovals =
                listOf(
                    grant.copy(action = "compile"),
                    grant.copy(trusted = false),
                    grant.copy(confirmation = ""),
                    grant.copy(workspace = target.workspace.copy(id = "different workspace")),
                    grant.copy(selectionFingerprint = ""),
                    grant.copy(selectionFingerprint = "older"),
                )
            for (invalid in invalidApprovals) {
                rejected(run.launch(plan.copy(request = request.copy(grant = invalid)), invalid), "sdk.unapproved")
            }
            rejected(run.launch(plan.copy(resolvedBuild = null), grant), "sdk.run-selection")
            val edited = plan.copy(request = request.copy(destinationId = "emulator"))
            rejected(run.launch(edited, grant), "sdk.run-selection")

            val file = Path.of(archive.uri)
            Files.writeString(file, "changed", APPEND)
            rejected(run.launch(plan, grant), "sdk.stale-artefact")
            Files.delete(file)
            rejected(run.launch(plan, grant), "sdk.stale-artefact")
        }
    }

    @Test
    fun admitsOnlyBuildReferencesForTheSelectedTargetAndSupportedLocalFormats() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val archive = sdkStarterWrapperArchive(project.root, target)
        val request = sdkLocalLaunchRequest(target).copy(build = archive)
        SargaSdkAdapter().use { adapter ->
            val offered =
                listOf(
                    archive.copy(target = target.copy(graphFingerprint = "older")),
                    archive.copy(format = "blend"),
                    archive.copy(uri = URI.create("https://example.invalid/review.jar")),
                    archive.copy(identity = "unverified"),
                )
            for (build in offered) {
                assertEquals("sdk.run-build", failure(adapter.resolve(request.copy(build = build))))
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT", matches = ".+")
    fun reviewsTheExactSavedCourseEntriesWithoutStartingUnreal() {
        val course = SdkCourseDebugFixture("SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT")
        SargaSdkAdapter().use { adapter ->
            val archive = course.archive(adapter)
            val entries = listOf(":course-server", ":course-client")
            val planned =
                entries.map { entry ->
                    val request = course.launch(archive, entry)
                    val query =
                        RunDestinationQuery(
                            course.target,
                            archive,
                            entry = entry,
                            role = request.roles.single(),
                        )
                    val destination = value(adapter.destinationOptions(query)).single { it.id == request.destinationId }
                    val plan = value(adapter.resolve(request))
                    assertEquals(archive, plan.resolvedBuild)
                    assertEquals(entry, plan.request.entry)
                    assertEquals(destination, plan.destination)
                    assertFalse(plan.installRequired)
                    assertTrue(plan.prerequisites.isEmpty())
                    assertEquals(plan, value(adapter.resolve(request)))
                    plan.request
                }
            val server = planned.first()
            val changedRef = archive.copy(uri = course.root.resolve("sarga.project.json").toUri())
            val invalid =
                listOf(
                    server.copy(entry = null),
                    server.copy(entry = ":unlisted-entry"),
                    server.copy(roles = listOf("client")),
                    server.copy(roles = listOf("server", "client")),
                    server.copy(variant = "unreviewed"),
                    server.copy(map = "/Game/AnotherMap"),
                    server.copy(build = changedRef),
                )
            for (selection in invalid) {
                assertEquals("sdk.run-review", failure(adapter.resolve(selection)), selection.toString())
            }
        }
    }

    private fun rejected(
        operation: Operation<RunSession>,
        code: String,
    ) {
        val events = operation.events().use { it.toList() }
        assertEquals(code, failure(checkNotNull(events.last().terminal)))
        assertTrue(events.none { it.stage == "process-started" })
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

internal fun sdkLocalLaunchRequest(target: TargetRef): LaunchRequest {
    val grant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "approved")
    return LaunchRequest(
        target,
        null,
        "local",
        target.target,
        null,
        null,
        emptyList(),
        emptyList(),
        false,
        grant,
    )
}

internal fun sdkStarterWrapperArchive(
    root: Path,
    target: TargetRef,
): ArtefactRef {
    val archive = root.resolve("gradle/wrapper/gradle-wrapper.jar")
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive))
    return ArtefactRef(archive.toUri(), "jar", HexFormat.of().formatHex(fingerprint), target, null, null)
}
