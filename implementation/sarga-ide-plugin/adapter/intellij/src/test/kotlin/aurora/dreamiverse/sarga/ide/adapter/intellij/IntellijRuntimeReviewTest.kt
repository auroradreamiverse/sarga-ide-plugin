package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI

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
