package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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
    fun sendsTheReviewedDestinationThroughCatalogueRecheckAndBuildAdmission() {
        val destination = "local-desktop"
        replay.respond("build.actions.list", actions)
        val choices = (adapter.actions(replay.target, destination) as Result.Success).value
        val approved = choices.single { it.id == "plan-archive" }
        val bound =
            request.copy(
                declaredAction = approved,
                destinationId = destination,
                grant = request.grant.copy(selectionFingerprint = approved.selectionFingerprint),
            )
        replay.respond("build.actions.list", actions)
        admit()
        replay.records("operation.observe", recorded, 0)

        assertEquals(bound, (build(bound).last().terminal as Result.Success).value.request)
        assertEquals(List(3) { destination }, (0..2).map { sdkIdeText(replay.payload(it), "destinationId") })
    }

    @Test
    fun rejectsADestinationChangeBeforeStartingAReviewedBuild() {
        val destination = "local-desktop"
        replay.respond("build.actions.list", actions)
        val choices = (adapter.actions(replay.target, destination) as Result.Success).value
        val approved = choices.single { it.id == "plan-archive" }
        val changed =
            request.copy(
                declaredAction = approved,
                destinationId = "desktop-packaged",
                grant = request.grant.copy(selectionFingerprint = approved.selectionFingerprint),
            )
        replay.respond("build.actions.list", actions)

        assertEquals("sdk.build-selection-stale", failureCode(build(changed).last()))
        assertEquals(2L, replay.requestCount())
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

    @ParameterizedTest
    @CsvSource(
        "different operation,Sarga returned a receipt for a different build selection.",
        "different target,Sarga returned a receipt for a different build selection.",
        "different variant,Sarga returned a receipt for a different build selection.",
        "different profile,Sarga returned a receipt for a different build selection.",
        "untyped directory,Sarga returned an invalid build output directory flag.",
        "untyped workflow directory,Sarga returned an invalid build output directory flag.",
        "invalid digest,Sarga returned an invalid build receipt digest.",
        "changed bytes,The build output differs from its SDK receipt.",
        "invalid production,Sarga returned an invalid build receipt production state.",
        "wrong output kind,The build receipt must identify an output in its Sarga project.",
    )
    fun refusesCompileReceiptsThatDoNotIdentifyTheReviewedCourseBuild(
        reason: String,
        message: String,
    ) {
        replay.respond("build.actions.list", actions)
        admit()
        val receipt = recorded[1].items("receipts").single() as ObjectNode
        when (reason) {
            "different operation" -> receipt.put("operationId", "other-build")
            "different target" -> receipt.put("targetId", ":other")
            "different variant" -> receipt.put("variantId", "other-variant")
            "different profile" -> receipt.put("profileId", "other-profile")
            "untyped directory" -> receipt.put("directory", "false")
            "untyped workflow directory" -> receipt.putObject("workflow").put("directory", 0)
            "invalid digest" -> receipt.put("digest", "not-a-digest")
            "changed bytes" -> Files.writeString(replay.scope.root.resolve("classes.jar"), "replaced")
            "invalid production" -> receipt.put("producedOrReused", "unknown")
            else -> receipt.put("directory", true)
        }
        replay.records("operation.observe", recorded, 0)

        val failed = build(request).last()

        assertEquals(OperationPhase.FAILED, failed.phase)
        assertEquals("sdk.ide-observe", failureCode(failed))
        assertEquals(message, failed.diagnostics.single().message)
        assertTrue(failed.outputs.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "missing receipt,Sarga selected a launch output without a build receipt.",
        "wrong digest,The launch output does not match the published build receipt.",
        "wrong format,The launch output does not match the published build receipt.",
    )
    fun rejectsAForeignPrimaryLaunchButKeepsTheVerifiedCourseOutputs(
        reason: String,
        message: String,
    ) {
        replay.respond("build.actions.list", actions)
        admit()
        val selected = recorded.last().required("result").required("primaryLaunchReceipt") as ObjectNode
        when (reason) {
            "missing receipt" -> selected.put("receiptId", "different-package")
            "wrong digest" -> selected.put("digest", "0".repeat(64))
            else -> selected.put("format", "jvm-class-archive")
        }
        replay.records("operation.observe", recorded, 0)

        val failed = build(request).last()

        assertEquals(OperationPhase.FAILED, failed.phase)
        assertEquals(message, failed.diagnostics.single().message)
        assertEquals(listOf("jvm-class-archive", "sarga-plan-archive"), failed.outputs.map { it.format })
    }

    @Test
    fun keepsReusedOutputsWhenTheSdkExplicitlyReportsNoPrimaryLaunch() {
        replay.respond("build.actions.list", actions)
        admit()
        for (envelope in recorded) {
            for (record in envelope.findParents("producedOrReused")) {
                val receipt = record as ObjectNode
                receipt.put("producedOrReused", "reused")
                if (sdkIdeText(receipt, "format") == "jvm-class-archive") receipt.putNull("launch")
            }
        }
        (recorded.last().required("result") as ObjectNode).putNull("primaryLaunchReceipt")
        replay.records("operation.observe", recorded, 0)

        val finished = build(request).last()
        val output = (finished.terminal as Result.Success).value

        assertEquals(OperationPhase.COMPLETED, finished.phase)
        assertNull(output.primary)
        assertTrue(output.reused)
        assertEquals(listOf("jvm-class-archive", "sarga-plan-archive"), output.produced.map { it.format })
    }

    @Test
    fun keepsTheNativeCatalogueDenialDuringCheckAndBuildWithoutStartingAnAction() {
        replay.fail("build.actions.list", "COURSE_BUILD_REVIEW_STALE")
        replay.fail("build.actions.list", "COURSE_BUILD_REVIEW_STALE")

        val preflight = adapter.check(request) as Result.Failure
        val terminal = build(request).last()

        assertEquals("COURSE_BUILD_REVIEW_STALE", preflight.diagnostics.single().code)
        assertEquals(preflight.diagnostics, (terminal.terminal as Result.Failure).diagnostics)
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["target changed", "path missing", "sdk refused"])
    fun refusesNativeSourceEntryWhenItsBuildSelectionCannotBeRechecked(reason: String) {
        val project = replay.scope.root
        val graph =
            """
            {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],"targets":[{"id":":course"}]}
            """.trimIndent()
        val declarations = Files.writeString(project.resolve("sarga.project.json"), graph)
        val authored = Files.writeString(project.resolve("Course.sarga"), "class Course")
        val source = SourceSnapshot(replay.target, authored.toUri(), 1, Files.readString(authored))
        val code =
            when (reason) {
                "path missing" -> {
                    Files.delete(declarations)
                    val missing = adapter.sourceEntry(source, null) as Result.Failure
                    assertEquals(0L, replay.requestCount())
                    missing.diagnostics.single().code
                }

                "sdk refused" -> {
                    replay.fail("build.actions.list", "COURSE_BUILD_REVIEW_STALE")
                    val refused = adapter.sourceEntry(source, null) as Result.Failure
                    assertEquals(1L, replay.requestCount())
                    refused.diagnostics.single().code
                }

                else -> {
                    replay.respond("build.actions.list", actions)
                    val response =
                        replay.pauseReply(0).use {
                            val pending = CompletableFuture.supplyAsync { adapter.sourceEntry(source, null) }
                            replay.awaitRequest(0)
                            Files.writeString(declarations, graph.replace(":course", ":another-course"))
                            pending
                        }
                    val expired = response.get(10, TimeUnit.SECONDS) as Result.Failure
                    assertEquals(1L, replay.requestCount())
                    assertEquals(
                        "Sarga project declarations changed while resolving the selected source.",
                        expired.diagnostics.single().message,
                    )
                    expired.diagnostics.single().code
                }
            }
        assertEquals(if (reason == "sdk refused") "COURSE_BUILD_REVIEW_STALE" else "sdk.native-source-entry", code)
    }

    @Test
    fun refusesBuildActionsFromAnotherWorkspaceRevisionBeforeQueryingTheSdk() {
        val provider = SdkExecutionProvider(replay.channel, SdkResultMapper())
        val current = replay.target
        val newer = current.copy(workspace = current.workspace.copy(revision = current.workspace.revision + 1))

        val reply = provider.actions(newer, "local-desktop") as Result.Failure

        assertEquals("sdk.workspace", reply.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun refusesToOfferBuildActionsWhenTheBoundSdkProcessHasClosed() {
        val provider = SdkExecutionProvider(replay.channel, SdkResultMapper())
        replay.channel.close()

        val reply = provider.actions(replay.target, "local-desktop") as Result.Failure

        assertEquals("sdk.build-actions", reply.diagnostics.single().code)
        assertEquals("The Sarga SDK workspace connection is closed.", reply.diagnostics.single().message)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun requiresADestinationBoundActionBeforeReviewingOrStartingItsBuild() {
        val selected = request.copy(destinationId = "local-desktop")

        val review = adapter.check(selected) as Result.Failure
        val terminal = build(selected).last()
        val failure = terminal.terminal as Result.Failure

        assertEquals("sdk.build-selection", review.diagnostics.single().code)
        assertEquals("Review the SDK build action for the selected destination.", review.diagnostics.single().message)
        assertEquals(review.diagnostics, failure.diagnostics)
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "failed,Sarga returned no diagnostic for the build failure.",
        "cancelled,Sarga returned no diagnostic for the build failure.",
    )
    fun reportsAnUnattributedNativeAbortWhileKeepingTheVerifiedCompileResult(
        status: String,
        message: String,
    ) {
        replay.respond("build.actions.list", actions)
        admit()
        val terminal = recorded.last().deepCopy<ObjectNode>()
        terminal.put("status", status).putNull("result")
        terminal.putArray("diagnostics")
        terminal.withArray("receipts").remove(1)
        terminal.withArray("receiptIds").remove(1)
        replay.records("operation.observe", recorded.take(3) + listOf(terminal), sdkIdeFailureExit(status))

        val finished = build(request).last()

        assertEquals(OperationPhase.FAILED, finished.phase)
        assertEquals(message, (finished.terminal as Result.Failure).diagnostics.single().message)
        assertEquals("jvm-class-archive", finished.outputs.single().format)
    }

    @Test
    fun keepsNativeBuildActionsUnavailableOnAnSdkWithOnlyTheLegacyCompileSurface() {
        val old =
            SdkConnection(Path.of(replay.target.sdk), replay.target.workspace, "course", setOf("compile"), emptySet())

        old.use {
            val build = SdkNativeBuild(it)
            assertFalse(build.supports(request))
            assertTrue((build.actions(replay.target) as Result.Success).value.isEmpty())
        }
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun cancelsTheReviewedBuildBeforeAnyNativeActionIsAdmitted() {
        replay.respond("build.actions.list", actions)
        val start = java.util.concurrent.CountDownLatch(1)
        val operation =
            SdkOperation<BuildOutput>(request.action) {
                check(start.await(5, java.util.concurrent.TimeUnit.SECONDS))
                adapter.run(request, this)
            }

        try {
            assertTrue(operation.cancel() is Result.Success)
        } finally {
            start.countDown()
        }
        val finished = operation.events().use { it.toList().last() }

        assertEquals(OperationPhase.CANCELLED, finished.phase)
        assertEquals(SDK_CANCELLED_CODE, failureCode(finished))
        assertTrue(finished.outputs.isEmpty())
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun keepsTheCompileReceiptWhenAReportedSuccessfulBuildHasNoFinalResult() {
        replay.respond("build.actions.list", actions)
        admit()
        val terminal = recorded.last().deepCopy<ObjectNode>().putNull("result")
        terminal.withArray("receipts").remove(1)
        terminal.withArray("receiptIds").remove(1)
        replay.records("operation.observe", recorded.take(3) + listOf(terminal), 0)

        val finished = build(request).last()

        assertEquals(OperationPhase.FAILED, finished.phase)
        assertEquals("sdk.ide-observe", failureCode(finished))
        assertEquals("jvm-class-archive", finished.outputs.single().format)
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
