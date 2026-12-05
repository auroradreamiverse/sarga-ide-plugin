package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Replays the installed SDK's project plan to exercise invalid outcomes that the real SDK cannot emit on demand. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkNativeScaffoldProtocolTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var bindings: SdkBindings
    private lateinit var scaffolding: SdkNativeScaffolds
    private lateinit var query: ScaffoldStarterQuery
    private lateinit var plan: ObjectNode

    @BeforeEach
    fun bindToTheCapturedModelStarter() {
        replay = SdkRequestReplay(root, "main")
        replay.announceSession("recorded-scaffold-host")
        bindings = SdkBindings()
        scaffolding = SdkNativeScaffolds(bindings)
        val project = replay.scope.root
        val launcher = project.resolve("session-sdk")
        checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/replay-scaffold-sdk.sh"))
            .use { Files.copy(it, launcher) }
        check(launcher.toFile().setExecutable(true))
        Files.writeString(
            project.resolve("sdk-help.txt"),
            """
            --version          Show the Sarga version.
            ide                Connect an editor to the local JSON protocol.
            modules list       List available modules.
            """.trimIndent().prependIndent("  ") + "\n",
        )
        query =
            ScaffoldStarterQuery(
                replay.target.workspace,
                project.toUri(),
                "project",
                launcher.toString(),
                SourceDialect.KOTLIN,
            )
        plan =
            checkNotNull(javaClass.getResourceAsStream("/sdk-batch/model-project-plan.json"))
                .use { sdkIdeJson.readTree(it) as ObjectNode }
    }

    @AfterEach
    fun closeWorkspaceBinding() {
        bindings.close()
        replay.close()
    }

    @Test
    fun rejectsADifferentEchoedSelectionBeforeIssuingAnApproval() {
        val request = chooseStarter()
        (plan.required("selection") as ObjectNode).put("name", "different-gallery")
        replay.respond("project.plan", plan)

        val failure = scaffolding.preview(request) as Result.Failure

        assertEquals("The SDK returned a different starter selection.", failure.diagnostics.single().message)
        assertEquals("render-gallery", sdkIdeText(replay.payload(2).required("selection"), "name"))
        assertEquals(3L, replay.requestCount())
        assertTrue(Files.notExists(replay.scope.root.resolve("render-gallery")))
    }

    @ParameterizedTest
    @CsvSource(
        "different destination,The result does not match the approved project and file manifest.",
        "different manifest,The result does not match the approved project and file manifest.",
        "missing files,The applied SDK file does not match the reviewed bytes",
        "missing diagnostics,Sarga ended project creation without a diagnostic.",
        "native failure,The native Gradle registration failed.",
    )
    fun refusesToReportCreationWithoutTheReviewedWrittenBytes(
        reason: String,
        message: String,
    ) {
        val request = chooseStarter()
        replay.respond("project.plan", plan)
        val preview = (scaffolding.preview(request) as Result.Success).value
        val receipt = sdkIdeJson.createObjectNode().put("projectUri", preview.destination.toASCIIString())
        receipt.set<ObjectNode>("writtenFiles", plan.required("files").deepCopy())
        receipt.set<ObjectNode>("registrations", plan.required("registrations").deepCopy())
        publishResult(reason, preview, receipt)
        val approval = ActionGrant(preview.workspace, "project.create", true, preview.fingerprint, "Review gallery")

        val failure = scaffolding.apply(preview, approval) as Result.Failure

        assertTrue(
            failure.diagnostics
                .single()
                .message
                .startsWith(message),
            failure.diagnostics.toString(),
        )
        val grant = replay.payload(3).required("review")
        assertEquals(sdkIdeText(plan, "planId"), sdkIdeText(grant, "planId"))
        assertEquals(sdkIdeText(plan, "planRevision"), sdkIdeText(grant, "planRevision"))
        assertTrue(Files.notExists(Path.of(preview.destination)))
        assertEquals(
            "sdk.project-review",
            (scaffolding.apply(preview, approval) as Result.Failure).diagnostics.single().code,
        )
        assertEquals(5L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["untrusted", "different action", "workspace revision", "different plan", "empty confirmation"],
    )
    fun leavesTheReviewedProjectUntouchedWithoutExactApproval(reason: String) {
        val request = chooseStarter()
        replay.respond("project.plan", plan)
        val preview = (scaffolding.preview(request) as Result.Success).value
        val approved = ActionGrant(preview.workspace, "project.create", true, preview.fingerprint, "Review gallery")
        val unrelated =
            when (reason) {
                "untrusted" -> approved.copy(trusted = false)
                "different action" -> approved.copy(action = "project.preview")
                "workspace revision" -> approved.copy(workspace = preview.workspace.copy(revision = 2))
                "different plan" -> approved.copy(selectionFingerprint = "another-preview")
                else -> approved.copy(confirmation = "")
            }

        val result = scaffolding.apply(preview, unrelated) as Result.Failure

        assertEquals("Approve this exact native project plan before applying it.", result.diagnostics.single().message)
        assertEquals(3L, replay.requestCount())
        assertTrue(Files.notExists(Path.of(preview.destination)))
    }

    @Test
    fun preservesTheNativeReasonWhenTheStarterCannotBePlanned() {
        val request = chooseStarter()
        replay.fail("project.plan", "STALE_SELECTION")

        val result = scaffolding.preview(request) as Result.Failure

        assertEquals("STALE_SELECTION", result.diagnostics.single().code)
        assertEquals(3L, replay.requestCount())
        assertTrue(Files.notExists(replay.scope.root.resolve("render-gallery")))
    }

    @Test
    fun refusesAConflictingFilePlanBeforeWritingAnySdkFiles() {
        val request = chooseStarter()
        plan
            .putArray("conflicts")
            .addObject()
            .put("code", "SCAFFOLD_PATH_CONFLICT")
            .put("message", "The project destination already has an authored build file.")
        replay.respond("project.plan", plan)
        val preview = (scaffolding.preview(request) as Result.Success).value
        val approved = ActionGrant(preview.workspace, "project.create", true, preview.fingerprint, "Review gallery")
        assertEquals("SCAFFOLD_PATH_CONFLICT", preview.diagnostics.single().code)

        val rejected = scaffolding.apply(preview, approved) as Result.Failure

        assertEquals(
            "The native project preview changed, has conflicts, or expired. Preview it again.",
            rejected.diagnostics.single().message,
        )
        assertEquals(3L, replay.requestCount())
        assertTrue(Files.notExists(Path.of(preview.destination)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["outside workspace", "regular file"])
    fun requiresAnOwnedParentBeforeDiscoveringProjectStarters(reason: String) {
        val parent =
            if (reason == "outside workspace") {
                Files.createTempDirectory(root.toRealPath().parent, "other-sarga-workspace")
            } else {
                Files.writeString(replay.scope.root.resolve("settings.gradle.kts"), "rootProject.name = \"gallery\"")
            }
        try {
            val result = scaffolding.starters(query.copy(parent = parent.toUri())) as Result.Failure
            assertEquals("sdk.project-review", result.diagnostics.single().code)
            assertEquals("Select a parent inside the open workspace.", result.diagnostics.single().message)
            assertEquals(0L, replay.requestCount())
        } finally {
            if (reason == "outside workspace") Files.delete(parent)
        }
    }

    @Test
    fun keepsProjectDiscoveryUnavailableOnAnSdkWithoutItsIdeEndpoint() {
        val help = replay.scope.root.resolve("sdk-help.txt")
        Files.writeString(
            help,
            "  --version          Show the Sarga version.\n  modules list       List available modules.\n",
        )

        val list = scaffolding.starters(query) as Result.Success
        val preview = scaffolding.preview(gallery()) as Result.Failure

        assertTrue(list.value.isEmpty())
        assertEquals("sdk.unsupported", preview.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun requiresASelectedStarterBeforeRequestingAProjectPlan() {
        val preview = scaffolding.preview(gallery()) as Result.Failure

        assertEquals("sdk.project-review", preview.diagnostics.single().code)
        assertEquals("Choose an offered SDK starter.", preview.diagnostics.single().message)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun retainsASdkApplyDenialAndRequiresAFreshReviewBeforeRetrying() {
        val request = chooseStarter()
        replay.respond("project.plan", plan)
        val reviewed = (scaffolding.preview(request) as Result.Success).value
        val approved = ActionGrant(reviewed.workspace, "project.create", true, reviewed.fingerprint, "Review gallery")
        replay.fail("project.apply", "STALE_SELECTION")

        val denied = scaffolding.apply(reviewed, approved) as Result.Failure

        assertEquals("STALE_SELECTION", denied.diagnostics.single().code)
        assertEquals(
            "sdk.project-review",
            (scaffolding.apply(reviewed, approved) as Result.Failure).diagnostics.single().code,
        )
        assertEquals(4L, replay.requestCount())
        assertTrue(Files.notExists(Path.of(reviewed.destination)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["same workspace", "another id", "another root", "all workspaces"])
    fun discardsOnlyTheGalleryApprovalsOwnedByAClosedWorkspace(owner: String) {
        val request = chooseStarter()
        replay.respond("project.plan", plan)
        val reviewed = (scaffolding.preview(request) as Result.Success).value
        val approved = ActionGrant(reviewed.workspace, "project.create", true, reviewed.fingerprint, "Review gallery")
        val workspace = reviewed.workspace
        val closesPlan = owner == "same workspace" || owner == "all workspaces"
        when (owner) {
            "same workspace" -> scaffolding.release(workspace.copy(revision = workspace.revision + 1))
            "another id" -> scaffolding.release(workspace.copy(id = "other-workspace"))
            "another root" -> scaffolding.release(workspace.copy(root = root.resolve("other-workspace").toUri()))
            else -> scaffolding.clear()
        }
        if (!closesPlan) replay.fail("project.apply", "PROJECT_IO_REJECTED")

        val result = scaffolding.apply(reviewed, approved) as Result.Failure

        assertEquals(if (closesPlan) "sdk.project-review" else "PROJECT_IO_REJECTED", result.diagnostics.single().code)
        assertEquals(if (closesPlan) 3L else 4L, replay.requestCount())
        assertTrue(Files.notExists(Path.of(reviewed.destination)))
    }

    @Test
    fun preservesTheConnectionErrorWhenTheReviewedSdkCannotBeOpened() {
        val missing = root.resolve("missing-sdk").toString()

        val discovery = scaffolding.starters(query.copy(sdk = missing)) as Result.Failure
        val preview = scaffolding.preview(gallery().copy(sdk = missing)) as Result.Failure

        assertEquals("sdk.connection", discovery.diagnostics.single().code)
        assertEquals(discovery.diagnostics, preview.diagnostics)
        assertEquals(0L, replay.requestCount())
    }

    private fun gallery(): ScaffoldRequest =
        ScaffoldRequest(
            query.workspace,
            query.parent,
            "render-gallery",
            query.kind,
            query.sdk,
            query.dialect,
            null,
            emptyList(),
            emptySet(),
            emptyList(),
            true,
        )

    private fun chooseStarter(): ScaffoldRequest {
        repeat(2) { replay.respond("project.starters.list", sdkObservationFixture("project-starters.json")) }
        val selection = (scaffolding.starters(query) as Result.Success).value.single { it.id == "model-test" }
        return gallery().copy(selectedStarter = selection)
    }

    private fun publishResult(
        reason: String,
        preview: ScaffoldPlan,
        receipt: ObjectNode,
    ) {
        val id = "recorded-project-application"
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", id)
        accepted
            .putObject("result")
            .put("operationId", id)
            .put("hostGeneration", "recorded-scaffold-host")
            .put("admittedRevision", "recorded-project-application")
        replay.records("project.apply", listOf(accepted), 0)

        val unsuccessful = reason in setOf("missing diagnostics", "native failure")
        val end = sdkIdeJson.createObjectNode().put("type", "terminal").put("operationId", id)
        end.put("status", if (unsuccessful) "failed" else "ok")
        when (reason) {
            "different destination" -> {
                receipt.put(
                    "projectUri",
                    Path
                        .of(preview.destination)
                        .parent
                        .toUri()
                        .toASCIIString(),
                )
            }

            "different manifest" -> {
                (receipt.items("writtenFiles").first() as ObjectNode).put("after", "0".repeat(64))
            }

            "native failure" -> {
                end
                    .putArray("diagnostics")
                    .addObject()
                    .put("code", "PROJECT_APPLY_FAILED")
                    .put("message", "The native Gradle registration failed.")
            }
        }
        if (!unsuccessful) end.set<ObjectNode>("result", receipt)
        replay.records("operation.observe", listOf(end), if (unsuccessful) 1 else 0)
    }
}
