package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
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
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Uses the recorded Course build at the protocol boundary for cases the live SDK cannot force deterministically. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkNativeBuildLifecycleTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var adapter: SdkNativeBuild
    private lateinit var actions: ObjectNode
    private lateinit var recorded: List<JsonNode>
    private lateinit var request: BuildRequest

    @BeforeEach
    fun openTheRecordedCourseBuild() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-sdk-host")
        adapter = SdkNativeBuild(replay.channel)
        actions = resource("actions.json").use { sdkIdeJson.readTree(it) as ObjectNode }
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        for (name in listOf("classes.jar", "plan.jar")) {
            resource(name).use { Files.copy(it, project.resolve(name)) }
        }
        val records = resource("events.json").use { sdkIdeJson.readTree(it) }
        records.findParents("uri").forEach { parent ->
            val file = Path.of(URI(sdkIdeText(parent, "uri"))).fileName
            (parent as ObjectNode).put("uri", project.resolve(file).toUri().toASCIIString())
        }
        recorded = records.toList()
        val target = replay.target
        val grant =
            ActionGrant(target.workspace, "plan-archive", true, target.graphFingerprint, "Review Course archive")
        request = BuildRequest(target, "jvm", "main", "macos", "aarch64", "local-jvm", "plan-archive", grant)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun publishesTheExactCourseArchiveAndKeepsTheOriginalRequest() {
        replay.respond("build.actions.list", actions)
        admit()
        replay.records("operation.observe", recorded, 0)
        val events = build(request)
        val terminal = events.last()
        val output = (terminal.terminal as Result.Success).value
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        assertEquals(request, output.request)
        assertEquals("sarga-plan-archive", output.primary?.format)
        assertEquals(listOf(":course-play"), output.primary?.launch?.entries)
        assertEquals(output.produced, terminal.outputs)
        val admission = replay.payload(1)
        assertEquals("plan-archive", sdkIdeText(admission, "actionId"))
        assertEquals("jvm", sdkIdeText(admission, "variantId"))
        assertEquals("local-jvm", sdkIdeText(admission, "profileId"))
        assertEquals(listOf("main"), admission.strings("roleIds"))
    }

    @Test
    fun rejectsAnSdkPrerequisiteBeforeBuildAdmission() {
        val packageAction = actions.items("items").last() as ObjectNode
        packageAction
            .withArray("prerequisites")
            .addObject()
            .put("code", "BUILD_PROFILE_UNAVAILABLE")
            .put("message", "The Course archive profile is disabled.")
        replay.respond("build.actions.list", actions)
        replay.respond("build.actions.list", actions)
        val checks = (adapter.check(request) as Result.Success).value
        val terminal = build(request).last()
        assertEquals("BUILD_PROFILE_UNAVAILABLE", checks.single().code)
        assertEquals(checks, (terminal.terminal as Result.Failure).diagnostics)
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun doesNotAdmitAnExpiredReviewOrChooseADifferentAction() {
        replay.respond("build.actions.list", actions)
        val packageAction = (adapter.actions(replay.target) as Result.Success).value.single { it.id == "plan-archive" }
        replay.respond("build.actions.list", actions)
        replay.respond("build.actions.list", actions)
        val stale = request.copy(declaredAction = packageAction.copy(inputRevision = "previous-course-revision"))
        val differentRole = request.copy(role = "server")
        assertEquals("sdk.build-selection-stale", failureCode(build(stale).last()))
        assertEquals("sdk.build-selection", failureCode(build(differentRole).last()))
        assertEquals(3L, replay.requestCount())
    }

    @Test
    fun retainsAnSdkRejectionFromBuildAdmission() {
        replay.respond("build.actions.list", actions)
        replay.fail("build.start", "STALE_SELECTION")
        val terminal = build(request).last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("STALE_SELECTION", failureCode(terminal))
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource("cancelled,CANCELLED", "failed,FAILED")
    fun preservesTheCompileReceiptWhenPackagingEndsEarly(
        status: String,
        phase: OperationPhase,
    ) {
        replay.respond("build.actions.list", actions)
        admit()
        val terminal = recorded.last().deepCopy<ObjectNode>()
        terminal.put("status", status).putNull("result")
        terminal.withArray("receipts").remove(1)
        terminal.withArray("receiptIds").remove(1)
        terminal
            .withArray("diagnostics")
            .addObject()
            .put("code", "PACKAGE_STOPPED")
            .put("message", "Course packaging ended after compilation.")
        replay.records("operation.observe", recorded.take(3) + listOf(terminal), sdkIdeFailureExit(status))
        val end = build(request).last()
        assertEquals(phase, end.phase)
        assertEquals("PACKAGE_STOPPED", failureCode(end))
        val compile = end.outputs.single()
        assertEquals("jvm-class-archive", compile.format)
        assertEquals(sdkIdeText(recorded.last(), "operationId"), compile.nativeOperationId)
    }

    @Test
    fun rejectsASummaryThatReversesAnAlreadyCompletedStage() {
        replay.respond("build.actions.list", actions)
        admit()
        val terminal = recorded.last().deepCopy<ObjectNode>()
        val stages = terminal.required("result").items("stages")
        (stages.first() as ObjectNode).put("state", "unexecuted")
        replay.records("operation.observe", recorded.dropLast(1) + listOf(terminal), 0)
        val events = build(request)
        val end = events.last()
        assertEquals(OperationPhase.FAILED, end.phase)
        assertEquals("Sarga changed the final outcome of build stage compile.", end.diagnostics.single().message)
        assertEquals(
            listOf(OperationPhase.RUNNING, OperationPhase.COMPLETED),
            events
                .filter {
                    it.stage == "compile"
                }.map { it.phase },
        )
        assertEquals(listOf("jvm-class-archive", "sarga-plan-archive"), end.outputs.map { it.format })
    }

    private fun admit() {
        val nativeId = sdkIdeText(recorded.last(), "operationId")
        val response = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", nativeId)
        response
            .putObject("result")
            .put("operationId", nativeId)
            .put("hostGeneration", "recorded-sdk-host")
            .put("admittedRevision", "recorded-course-build")
        replay.records("build.start", listOf(response), 0)
    }

    private fun build(selection: BuildRequest): List<OperationEvent<BuildOutput>> =
        SdkOperation<BuildOutput>(selection.action) { adapter.run(selection, this) }.events().use { it.toList() }

    private fun failureCode(outcome: OperationEvent<BuildOutput>): String =
        (outcome.terminal as Result.Failure).diagnostics.single().code

    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/sdk-build-observations/$name"))
}
