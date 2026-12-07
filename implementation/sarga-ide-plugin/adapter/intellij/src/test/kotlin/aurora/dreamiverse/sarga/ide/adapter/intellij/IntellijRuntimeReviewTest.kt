package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijRuntimeReviewTest : IntellijSdkPlatformTestCase() {
    private val service get() = project.service<IntellijRunDebugViews>()
    private val target =
        TargetRef(
            WorkspaceRef("course", URI("file:///course/"), 9),
            ":game",
            "course",
            "sarga-main",
            "course-graph-9",
            SourceDialect.KOTLIN,
        )
    private val build =
        ArtefactRef(
            target.workspace.root.resolve("build/Course.app"),
            "unreal.game.archive",
            "course-build-9",
            target,
            "Course",
            null,
            receiptId = "course-package-9",
        )
    private val run =
        RunRef(
            "run-course",
            build,
            "desktop-packaged",
            "client",
            "54",
            nativeRunId = "native-course",
            nativeBinding = SdkRuntimeBinding("build-9", "desktop-packaged", "game-client", "BeaconCourse"),
        )
    private val frame =
        RuntimeCaptureOption(
            "unreal-frame",
            "sarga-unreal-frame",
            "live",
            "supported",
            "frame-review-9",
            emptyList(),
            frame = 17,
        )
    private val trace =
        RuntimeCaptureOption("trace", "sarga-runtime-trace", "retained", "supported", "trace-review-9", emptyList())
    private val checkpoint =
        RuntimeObservation(
            run,
            "BeaconCourse",
            "live",
            42,
            emptyList(),
            revision = "checkpoint-42",
            profile = "desktop-editor",
            captureKinds = listOf(trace.id, frame.id),
            captureOptions = listOf(trace, frame),
        )

    fun testRunInspectionRequiresTheExactRoleAndObservation() {
        expectFailure("Select the exact Sarga run role.") {
            service.runtime("run.inspect", candidate(workflow(run = null)))
        }
        expectFailure("Sarga did not report a runtime checkpoint for this role.") {
            service.runtime("run.inspect", candidate(workflow(observation = null)))
        }
        expectFailure("The runtime checkpoint belongs to a different run.") {
            service.runtime(
                "run.inspect",
                candidate(workflow(observation = checkpoint.copy(run = run.copy(id = "sibling")))),
            )
        }
    }

    fun testContextualRuntimeActionPreservesTheProviderDiagnosticAndRejectsAnUnboundMenu() {
        expectFailure("Select the exact Sarga runtime action.") {
            service.runtime("run.capture", candidate(null))
        }
        val issue =
            Diagnostic("RUN_NOT_READY", "error", "Wait until the selected role reports readiness.", null, null, null)
        val failure =
            interact {
                runCatching { service.runtime("run.capture", candidate(workflow(), issue)) }
            }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains(issue.code))
        assertTrue(failure?.message.orEmpty().contains(issue.message))
    }

    fun testCaptureRejectsAnyUnavailableSupersededOrUnqualifiedFrame() {
        val prerequisite = Diagnostic("NO_FRAME", "error", "No frame was received from the SDK.", null, null, null)
        val unsupported = frame.copy(state = "unsupported")
        val unqualified = frame.copy(prerequisites = listOf(prerequisite))
        val changed = frame.copy(frame = 18)
        for ((offered, current) in listOf(
            unsupported to checkpoint.copy(captureOptions = listOf(unsupported)),
            unqualified to checkpoint.copy(captureOptions = listOf(unqualified)),
            changed to checkpoint,
        )) {
            expectFailure("The selected runtime capture changed. Open the current capture action.") {
                service.runtime("run.capture", candidate(workflow(observation = current, option = offered)))
            }
        }
    }

    fun testTheReviewedFrameUsesTheNativeRoleWorldAndCheckpointBeforeApproval() {
        val never =
            TestDialogManager.setTestInputDialog {
                fail("A reviewed frame must keep its exact index.")
                null
            }
        try {
            decline("Save unreal-frame for game-client · BeaconCourse · desktop-editor, checkpoint 42?") {
                service.runtime("run.capture", candidate(workflow(option = frame)))
            }
        } finally {
            TestDialogManager.setTestInputDialog(never)
        }
    }

    fun testInvalidFrameIndicesFailBeforeApproval() {
        for (value in listOf("-1", "9223372036854775808", "17.5")) {
            val input = TestDialogManager.setTestInputDialog { value }
            try {
                expectFailure("Enter a nonnegative frame index.") {
                    service.runtime(
                        "run.capture",
                        candidate(workflow(observation = checkpoint.copy(captureKinds = listOf(frame.id)))),
                    )
                }
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
        }
    }

    fun testEmptyFrameInputReviewsTheCurrentFrameAndCancellingLeavesItUnreviewed() {
        val workflow = workflow(observation = checkpoint.copy(captureKinds = listOf(frame.id)))
        val blank = TestDialogManager.setTestInputDialog { "   " }
        try {
            decline("Save unreal-frame for game-client · BeaconCourse · desktop-editor, checkpoint 42?") {
                service.runtime("run.capture", candidate(workflow))
            }
        } finally {
            TestDialogManager.setTestInputDialog(blank)
        }

        val cancelled = TestDialogManager.setTestInputDialog { null }
        val noReview =
            TestDialogManager.setTestDialog {
                fail("A dismissed frame input must not ask for approval.")
                Messages.NO
            }
        try {
            interact { service.runtime("run.capture", candidate(workflow)) }
        } finally {
            TestDialogManager.setTestDialog(noReview)
            TestDialogManager.setTestInputDialog(cancelled)
        }
    }

    fun testCapturePickerCanCancelOrSelectTraceWithoutRequestingAFrameIndex() {
        val workflow = workflow()
        select("Sarga Runtime Capture", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("trace", "unreal-frame"), labels)
            "trace"
        }
        interact { service.runtime("run.capture", candidate(workflow)) }

        select("Sarga Runtime Capture") { "trace" }
        decline("Save trace for game-client · BeaconCourse · desktop-editor, checkpoint 42?") {
            service.runtime("run.capture", candidate(workflow))
        }
    }

    fun testCaptureRequiresASdkRevisionAndAnAvailableCaptureKind() {
        expectFailure("The SDK did not return a checkpoint revision to review.") {
            val stale = checkpoint.copy(revision = null)
            service.runtime("run.capture", candidate(workflow(observation = stale, option = trace)))
        }
        expectFailure("The SDK reported no captures for this checkpoint.") {
            val empty = checkpoint.copy(captureKinds = emptyList(), captureOptions = emptyList())
            service.runtime("run.capture", candidate(workflow(observation = empty)))
        }
    }

    fun testNoNativeRuntimeRoleUsesTheSelectedEditorRoleAtReview() {
        val editor = run.copy(nativeBinding = null, role = "editor")
        val observation = checkpoint.copy(run = editor, world = null, profile = null)
        decline("Save trace for editor, checkpoint 42?") {
            service.runtime("run.capture", candidate(workflow(editor, observation, trace)))
        }
    }

    fun testResultsRequiresRunAndScopeBeforeOpeningTheToolWindow() {
        expectFailure("Select the exact Sarga run role.") { service.results(workflow(run = null)) }
        expectFailure("Sarga did not report Results for this run role.") { service.results(workflow()) }
    }

    fun testCaptureRejectsAnUnboundBuildBeforeRequestingApproval() {
        val noTarget = run.copy(build = build.copy(target = null))
        val observation = checkpoint.copy(run = noTarget)
        val noReview = TestDialogManager.setTestDialog { error("An unbound run cannot request a capture approval.") }
        try {
            val failure =
                interact {
                    runCatching { service.runtime("run.capture", candidate(workflow(noTarget, observation, trace))) }
                }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
        } finally {
            TestDialogManager.setTestDialog(noReview)
        }
    }

    fun testCaptureRequiresAManagedRunBeforeReadingSavedEvidence() {
        val inspection = IntellijRuntimeInspection(project.service(), project.service())
        for (selection in listOf(null, run)) {
            expectFailure("Select a managed SDK run to capture runtime evidence.") {
                inspection.show(selection, target, capture = true)
            }
        }
    }

    fun testCancellingRuntimeInspectionWithoutAManagedRunLeavesSavedEvidenceUntouched() {
        val inspection = IntellijRuntimeInspection(project.service(), project.service())
        for (selection in listOf(null, run)) {
            select("Sarga Runtime Inspection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Saved evidence"), labels)
                labels.single()
            }
            interact { inspection.show(selection, target, capture = false) }
        }
    }

    fun testOnlyTheCurrentCheckpointCanSupplyAReviewedCaptureChoice() {
        val unrelated = trace.copy(reviewRevision = "replaced-trace-review")
        expectFailure("The selected runtime capture changed. Open the current capture action.") {
            service.runtime("run.capture", candidate(workflow(option = unrelated)))
        }
    }

    fun testManagedRoleOffersLiveAndSavedInspectionBeforeOpeningEitherSource() {
        val inspection = IntellijRuntimeInspection(project.service(), project.service())
        val pinned =
            run.copy(
                sdkReview =
                    SdkRunReview(
                        "course",
                        "owner-9",
                        "sdk-9",
                        "graph-9",
                        "run-plan",
                        "revision-9",
                        build.identity,
                    ),
            )
        select("Sarga Runtime Inspection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("Live checkpoint", "Saved evidence"), labels)
            labels.first()
        }
        interact { inspection.show(pinned, target, capture = false) }
    }

    fun testCaptureChoiceCannotBeReusedWhenTheProviderOmittedItsOptions() {
        val missing = checkpoint.copy(captureOptions = emptyList())
        val unavailable = candidate(workflow(observation = missing, option = frame))
        expectFailure("The selected runtime capture changed. Open the current capture action.") {
            service.runtime("run.capture", unavailable)
        }
    }

    fun testCompletedNonFrameCaptureKeepsTheReportedRoleAndRevisionAtApproval() {
        val nativeRole = checkNotNull(run.nativeBinding)
        val option =
            RuntimeCaptureOption("unreal-log", "sarga-unreal-log", "retained", "supported", "log-review", emptyList())
        val scope = checkpoint.copy(profile = null, captureOptions = listOf(option), captureKinds = listOf(option.id))
        decline("Save unreal-log for ${nativeRole.roleId} · BeaconCourse, checkpoint 42?") {
            service.runtime("run.capture", candidate(workflow(observation = scope)))
        }
    }

    fun testCaptureDoesNotInventAFramePositionForAReviewedTrace() {
        val noFrame =
            TestDialogManager.setTestInputDialog {
                error(
                    "A trace capture requested an Unreal frame number.",
                )
            }
        try {
            val current = checkpoint.copy(captureKinds = listOf(trace.id), captureOptions = listOf(trace))
            decline("Save trace for game-client · BeaconCourse · desktop-editor, checkpoint 42?") {
                service.runtime("run.capture", candidate(workflow(observation = current, option = trace)))
            }
        } finally {
            TestDialogManager.setTestInputDialog(noFrame)
        }
    }

    fun testAnUnboundRoleDoesNotRequestLogsFromAnotherTarget() {
        val inspection = IntellijRuntimeInspection(project.service(), project.service())
        expectFailure("Select the exact Sarga run role.") { inspection.showLogs(workflow(run = null)) }
        val loose = run.copy(build = build.copy(target = null))
        val failure = interact { runCatching { inspection.showLogs(workflow(run = loose)) }.exceptionOrNull() }
        assertTrue(failure is IllegalStateException)
    }

    fun testSavedEvidenceOnTheExactRegisteredCourseTargetExplainsWhenNoCapturesExist() {
        val owner = installedCourse()
        val receipts = interact { readSavedArtefacts(requests, owner) }
        assertTrue(receipts.any { it.isAvailable() && it.ref.receiptId != null })
        assertTrue(
            receipts.none {
                it.isAvailable() && it.ref.format in
                    setOf(
                        "sarga-runtime-trace",
                        "sarga-unreal-log",
                        "sarga-unreal-insights",
                        "sarga-unreal-frame",
                    )
            },
        )
        select("Sarga Runtime Inspection") { labels -> labels.single { it == "Saved evidence" } }
        val inspection = IntellijRuntimeInspection(requests, project.service())
        expectFailure("No saved SDK runtime captures are available for this target.") {
            inspection.show(null, owner, capture = false)
        }
    }

    fun testRevokedLiveCheckpointKeepsTheInstalledSdkDiagnosticForAnArchivedRole() {
        val archived = archivedBeaconRun()
        val topics = inspectionTopics(archived)
        val current = checkpoint.copy(run = archived, world = archived.nativeBinding?.worldId)
        val expected = sdkInspectionFailure(InspectionQuery(archived, current.world, null, topics, current.sequence))
        expectFailure(expected) {
            service.runtime("run.inspect", candidate(workflow(archived, current)))
        }
    }

    fun testAFormerSdkRuntimeOwnerCannotReuseTheLiveCheckpointByDroppingTheWorld() {
        val archived = archivedBeaconRun().copy(nativeBinding = null)
        val current = checkpoint.copy(run = archived, world = null)
        val expected =
            sdkInspectionFailure(InspectionQuery(archived, null, null, inspectionTopics(archived), current.sequence))
        expectFailure(expected) {
            service.runtime("run.inspect", candidate(workflow(archived, current)))
        }
    }

    fun testExplicitFrameReviewQueriesTheArchivedRoleBeforeOfferingAnyCaptureApproval() {
        val archived = archivedBeaconRun()
        val current =
            checkpoint.copy(
                run = archived,
                world = archived.nativeBinding?.worldId,
                captureKinds = listOf("unreal-frame"),
            )
        val expected =
            sdkInspectionFailure(
                InspectionQuery(
                    archived,
                    current.world,
                    null,
                    inspectionTopics(archived),
                    current.sequence,
                    captureFrame = 17,
                ),
            )
        val input =
            TestDialogManager.setTestInputDialog { prompt ->
                assertEquals("Leave empty to capture the current frame.", prompt)
                "17"
            }
        val approval = TestDialogManager.setTestDialog { error("The SDK did not review the requested frame: $it") }
        try {
            expectFailure(expected) { service.runtime("run.capture", candidate(workflow(archived, current))) }
        } finally {
            TestDialogManager.setTestDialog(approval)
            TestDialogManager.setTestInputDialog(input)
        }
    }

    fun testDirectRuntimeInspectionSelectsTheArchivedCheckpointInTheInstalledSdk() {
        val archived = previouslyManagedBeaconRun()
        val target = checkNotNull(archived.build.target)
        val expected = sdkInspectionFailure(InspectionQuery(archived, null, null, inspectionTopics(archived), null))
        select("Sarga Runtime Inspection") { labels -> labels.single { it == "Live checkpoint" } }
        val inspection = IntellijRuntimeInspection(requests, project.service())
        expectFailure(expected) { inspection.show(archived, target, capture = false) }
    }

    fun testDirectCaptureMustRefreshTheArchivedRoleBeforeAskingForAKind() {
        val archived = previouslyManagedBeaconRun()
        val target = checkNotNull(archived.build.target)
        val expected =
            sdkInspectionFailure(InspectionQuery(archived, null, null, setOf("boundary", "process", "source"), null))
        val inspection = IntellijRuntimeInspection(requests, project.service())
        val approval =
            TestDialogManager.setTestDialog {
                error(
                    "The archived run must be refreshed before review: $it",
                )
            }
        try {
            expectFailure(expected) { inspection.show(archived, target, capture = true) }
        } finally {
            TestDialogManager.setTestDialog(approval)
        }
    }

    fun testCaptureChoiceOnlyAcceptsItsExactReviewPinAndAvailability() {
        val mismatches =
            listOf(
                frame.copy(reviewRevision = "old-frame-checkpoint"),
                frame.copy(selectionMode = "retained"),
                frame.copy(format = "sarga-unreal-log"),
                frame.copy(id = "trace", format = trace.format),
                frame.copy(frame = null),
            )
        for (offered in mismatches) {
            expectFailure("The selected runtime capture changed. Open the current capture action.") {
                service.runtime("run.capture", candidate(workflow(option = offered)))
            }
        }
    }

    fun testCaptureOfADeclaredRuntimeLogDoesNotRequireTheFrameOrdinalOrWorld() {
        val archivedRole = run.copy(role = "replay", nativeBinding = null)
        val log =
            RuntimeCaptureOption("unreal-log", "sarga-unreal-log", "retained", "supported", "log-revision", emptyList())
        val current =
            checkpoint.copy(
                run = archivedRole,
                world = null,
                profile = "desktop",
                captureKinds = emptyList(),
                captureOptions = listOf(log),
            )
        val input = TestDialogManager.setTestInputDialog { error("Log capture cannot request a frame index.") }
        try {
            decline("Save unreal-log for replay · desktop, checkpoint 42?") {
                service.runtime("run.capture", candidate(workflow(archivedRole, current, log)))
            }
        } finally {
            TestDialogManager.setTestInputDialog(input)
        }
    }

    private fun installedCourse(): TargetRef {
        val root = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        return snapshot.targets.single { it.ref.target == "course" }.ref
    }

    private fun archivedBeaconRun(): RunRef {
        val evidence = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val response =
            JsonParser
                .parseString(
                    Files.readString(evidence.resolve("beacon-archived-run-actions.json")),
                ).asJsonObject
        val context = decode<IntellijActionContext>(response.get("value"))
        val archived =
            checkNotNull(
                context.actions
                    .single { it.id == "run.results" }
                    .candidates
                    .single()
                    .workflow
                    ?.run,
            )
        val previous = checkNotNull(archived.build.target)
        val current = interact { requests.read { it.openProject(OpenProject(previous.workspace.root)) } }
        val target = current.targets.single { it.ref.target == previous.target && it.ref.module == previous.module }.ref
        assertTrue(Files.isDirectory(Path.of(target.workspace.root)))
        return archived.copy(build = archived.build.copy(target = target))
    }

    private fun previouslyManagedBeaconRun(): RunRef {
        val run = archivedBeaconRun()
        val operation = checkNotNull(run.nativeOperationId)
        val target = checkNotNull(run.build.target)
        return run.copy(
            sdkReview =
                SdkRunReview(
                    "closed-editor-session",
                    operation,
                    target.sdk,
                    target.graphFingerprint,
                    operation,
                    "retired-review",
                    run.build.identity,
                ),
        )
    }

    private fun sdkInspectionFailure(query: InspectionQuery): String =
        checkNotNull(
            interact {
                runCatching {
                    requests.query<RuntimeObservation>(
                        query,
                        SargaWorkflowServer::inspect,
                    )
                }.exceptionOrNull()?.message
            },
        )

    private fun inspectionTopics(run: RunRef): Set<String> =
        setOf("boundary", "process", "source") +
            if (run.nativeBinding?.worldId ==
                null
            ) {
                emptySet()
            } else {
                setOf("world", "entity", "visual", "gameplay", "replication")
            }

    private fun decline(
        expected: String,
        action: suspend () -> Unit,
    ) {
        val reviews = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog {
                reviews.add(it)
                Messages.NO
            }
        try {
            interact { action() }
            assertEquals(listOf(expected), reviews)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun expectFailure(
        message: String,
        action: suspend () -> Unit,
    ) {
        val failure = interact { runCatching { action() } }.exceptionOrNull()
        assertEquals(message, failure?.message)
    }

    private fun candidate(
        workflow: IntellijWorkflowChoice?,
        diagnostic: Diagnostic? = null,
    ) = IntellijActionCandidate(
        "Runtime evidence",
        target,
        null,
        null,
        null,
        null,
        "client",
        false,
        null,
        diagnostic,
        null,
        workflow,
        null,
    )

    private fun workflow(
        run: RunRef? = this.run,
        observation: RuntimeObservation? = checkpoint,
        option: RuntimeCaptureOption? = null,
    ) = IntellijWorkflowChoice(
        null,
        null,
        null,
        null,
        null,
        null,
        run,
        null,
        null,
        null,
        emptyList(),
        emptyList(),
        observation,
        option,
        null,
        null,
    )
}
