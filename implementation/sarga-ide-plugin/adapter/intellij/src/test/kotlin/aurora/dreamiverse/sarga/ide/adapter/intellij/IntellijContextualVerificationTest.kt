package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton

internal class IntellijContextualVerificationTest : IntellijSdkPlatformTestCase() {
    fun testSavedDistanceMatrixComparisonUsesTheSelectedReceiptPair() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_VERIFICATION_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(evidence.resolve("distance-project.json"))
        val expected = readEvidence<ComparisonView>(evidence.resolve("distance-matrix-comparison.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val receipts = interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
        val left = receipts.single { it.ref.receiptId == expected.before.receiptId }
        val right = receipts.single { it.ref.receiptId == expected.after.receiptId }
        assertEquals(expected.before.identity, left.ref.identity)
        assertEquals(expected.after.identity, right.ref.identity)
        withWindow { window ->
            val node =
                IntellijInventoryNode(
                    left.ref.format,
                    snapshot,
                    target = target,
                    entry =
                        IntellijInventoryEntry(
                            left.ref.format,
                            left.ref.receiptId,
                            IntellijInventorySelection.Result(left.ref),
                        ),
                )
            val anchor = IntellijActionAnchor(null, node, snapshot.workspace)
            interact { project.service<IntellijMenuContext>().invoke(anchor, "results.inspect") }
            val matrix = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Test Matrix", matrix.displayName)
            val text = checkNotNull(UIUtil.findComponentOfType(matrix.component, JBTextArea::class.java))
            assertTrue(text.text.contains(left.ref.identity))
            select(
                "Compare Sarga Test Results",
            ) { labels -> labels.single { it.startsWith(right.ref.receiptId.orEmpty()) } }
            val action = checkNotNull(findButton(matrix.component, "Compare Saved Matrices"))
            action.doClick()
            val result =
                interact(15_000) {
                    withTimeout(12_000) {
                        var current = currentComparison(window)
                        while (current == null) {
                            delay(25)
                            current = currentComparison(window)
                        }
                        current
                    }
                }
            assertTrue(result.contains("Before · ${left.ref.receiptId}"))
            assertTrue(result.contains("After · ${right.ref.receiptId}"))
        }
    }

    fun testArchivedBeaconRunLogsStayBoundToTheSelectedClient() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val path = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(path.resolve("beacon-project.json"))
        val historical = readEvidence<IntellijActionContext>(path.resolve("beacon-archived-run-actions.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val target = snapshot.targets.single { it.ref.target == "beacon-package" }.ref
        val selected =
            historical.actions
                .single { it.id == "run.results" }
                .candidates
                .single()
        val previous = checkNotNull(selected.workflow?.run)
        val run = previous.copy(build = previous.build.copy(target = target))
        val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
        val context = interact { requests.actionContext(IntellijActionSelection(subject, snapshot.workspace)) }
        val workflow =
            checkNotNull(
                context.actions
                    .single { it.id == "run.results" }
                    .candidates
                    .single()
                    .workflow,
            )
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles.add(it) }
        val runtime = IntellijRuntimeInspection(requests, project.service())
        interact { runtime.showLogs(workflow) }
        val console = consoles.single()
        assertEquals("Sarga logs · ${run.role} · ${run.destinationId}", console.displayName)
        val output = console.executionConsole as ConsoleViewImpl
        output.flushDeferredText()
        val text =
            output.editor
                ?.document
                ?.text
                .orEmpty()
        assertTrue(text.contains("Sarga reported no current logs for the selected run role."))
        assertFalse(text.contains(run.build.uri.toString()))
    }

    fun testSavedMatrixPresentsOnlyTheExactRetainedCellsAndTheirDestinations() {
        val matrix = retainedDistanceMatrix()
        withWindow { window ->
            interact { testActions.matrix(matrix.receipt) }
            val panel = testDetails(window, "Sarga Test Matrix")
            assertTrue(panel.contains("Matrix · ${matrix.receipt.receiptId} · ${matrix.receipt.identity}"))
            assertTrue(panel.contains("${matrix.failed.test.id} · ${matrix.failed.destination.id}"))
            assertFalse(panel.contains("correct-distance · " + matrix.failed.destination.id + " · passed"))
            assertNotNull(
                findButton(checkNotNull(window.contentManager.selectedContent).component, "Test Cell Actions"),
            )
        }
    }

    fun testSelectingASavedCellCanOpenItsReportedAssertionsAndBuildReceipt() {
        val matrix = retainedDistanceMatrix()
        val picked = matrix.failed
        val native = checkNotNull(picked.native)
        withWindow { window ->
            interact { testActions.matrix(matrix.receipt) }
            select("Saved Sarga Test Cells") { labels ->
                labels.single { it.contains(" · ${picked.test.id} · ") }
            }
            select("Actions for ${picked.test.id}") { labels ->
                labels.single { it == "View Test Results" || it == "View Test Result" }
            }
            checkNotNull(
                findButton(checkNotNull(window.contentManager.selectedContent).component, "Test Cell Actions"),
            ).doClick()
            val details = awaitTestDetails(window, "Sarga Test Result")
            assertTrue(details.contains("Cell · ${native.cellId} · ${native.selectionRevision}"))
            assertTrue(details.contains("Matrix · ${matrix.receipt.receiptId} · ${matrix.receipt.identity}"))
            val build = checkNotNull(picked.build)
            assertTrue(details.contains("Build · ${build.receiptId} · ${build.identity}"))
            for (assertion in native.assertions) {
                val status = if (assertion.passed) "Passed" else "Failed"
                assertTrue(details.contains("$status · ${assertion.id} · ${assertion.message.orEmpty()}"))
            }
        }
    }

    fun testCancellingSavedCellSelectionPreservesTheCurrentMatrixTab() {
        val matrix = retainedDistanceMatrix()
        withWindow { window ->
            interact { testActions.matrix(matrix.receipt) }
            val tab = window.contentManager.selectedContent
            val selected = CompletableDeferred<Unit>()
            select("Saved Sarga Test Cells", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                selected.complete(Unit)
                labels.single { it.contains(" · ${matrix.failed.test.id} · ") }
            }
            checkNotNull(findButton(checkNotNull(tab).component, "Test Cell Actions")).doClick()
            interact(8_000) { selected.await() }
            assertSame(tab, window.contentManager.selectedContent)
        }
    }

    fun testSavedMatrixWithoutReceiptIsRejectedBeforeLookingUpCells() {
        val matrix = retainedDistanceMatrix()
        verifyFailure("Select the exact saved test matrix.") {
            testActions.matrix(matrix.receipt.copy(receiptId = null))
        }
    }

    fun testUnavailableSavedMatrixRetainsItsIdentityAndExplainsWhyCellsCannotOpen() {
        val matrix = retainedDistanceMatrix()
        val badDigest = matrix.receipt.copy(identity = "0".repeat(64))
        withWindow { window ->
            interact { testActions.matrix(badDigest) }
            val details = testDetails(window, "Sarga Test Matrix")
            assertTrue(details.contains("Matrix · ${badDigest.receiptId} · ${badDigest.identity}"))
            assertTrue(details.trim().lineSequence().count() > 2)
            val panel = checkNotNull(window.contentManager.selectedContent).component
            assertNull(findButton(panel, "Test Cell Actions"))
            assertNotNull(findButton(panel, "Compare Saved Matrices"))
        }
    }

    fun testContextualSuiteRejectsACaseSelectionBeforeTestDiscovery() {
        val matrix = retainedDistanceMatrix()
        val context = IntellijContextTestSelection(matrix.failed.test, suite = false)
        val choice = testCandidate(matrix.target, test = context)
        verifyFailure("The selected test scope changed.") { testActions.contextual("test.run-suite", choice) }
    }

    fun testContextualCaseRejectsABuildFromAnotherTarget() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val other = matrix.target.copy(target = "other-smoke")
        val context =
            IntellijContextTestSelection(matrix.failed.test, TestBuildSelection(other, build.copy(target = other)))
        verifyFailure("The test build belongs to a different target.") {
            testActions.contextual("test.run-case", testCandidate(matrix.target, test = context))
        }
    }

    fun testContextualCaseRejectsASupersededSdkCatalogueRevision() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val discovered =
            interact { IntellijTestSelection(requests).catalogue(matrix.target, build) }
                .single { it.id == matrix.failed.test.id }
        val superseded =
            discovered.copy(
                native = checkNotNull(discovered.native).copy(catalogueRevision = "old-catalogue"),
            )
        val context = IntellijContextTestSelection(superseded, TestBuildSelection(matrix.target, build))
        verifyFailure("The selected test catalogue changed. Discover its tests again.") {
            testActions.contextual("test.run-case", testCandidate(matrix.target, test = context))
        }
    }

    fun testCancellingNativeCellSelectionSkipsTheRunApproval() {
        val matrix = retainedDistanceMatrix()
        val choice = reviewedDistanceCase(matrix)
        select("Review Sarga Test Cell", exit = DialogWrapper.CANCEL_EXIT_CODE) { it.first() }
        val dialog = TestDialogManager.setTestDialog { message -> error("Unexpected approval: $message") }
        try {
            interact { testActions.contextual("test.run-case", choice) }
        } finally {
            TestDialogManager.setTestDialog(dialog)
        }
    }

    fun testDeclinedRunReviewKeepsTheExactNativeCaseBuildAndDestination() {
        val matrix = retainedDistanceMatrix()
        val choice = reviewedDistanceCase(matrix)
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        select("Review Sarga Test Cell") { labels -> labels.single { it.contains(matrix.failed.destination.id) } }
        val original =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.startsWith("Run this Sarga test?"))
                assertTrue(message.contains("${matrix.failed.test.suite} · ${matrix.failed.test.id}"))
                assertTrue(message.contains(checkNotNull(matrix.failed.build).identity))
                assertTrue(message.contains(matrix.failed.destination.id))
                Messages.NO
            }
        try {
            interact { testActions.contextual("test.run-case", choice) }
        } finally {
            TestDialogManager.setTestDialog(original)
        }
        assertEmpty(consoles)
    }

    fun testCompareRejectsACellWithoutRetainedEvidence() {
        val matrix = retainedDistanceMatrix()
        val copied =
            matrix.failed.copy(
                native = checkNotNull(matrix.failed.native).copy(matrixReceipt = null),
                evidence = emptyList(),
            )
        val choice = testCandidate(matrix.target, result = copied)
        verifyFailure("This cell has no saved result to compare.") {
            testActions.contextual("test.compare", choice)
        }
    }

    fun testUnavailableTestActionSurfacesTheSdkReasonBeforeOpeningAPicker() {
        val matrix = retainedDistanceMatrix()
        val reason =
            Diagnostic("TEST_BUILD_STALE", "error", "Compile the target again before testing.", null, null, null)
        val choice = reviewedDistanceCase(matrix).copy(diagnostic = reason)
        verifyFailure(reason.description()) { testActions.contextual("test.run-case", choice) }
    }

    private val testActions get() = project.service<IntellijTesting>()

    fun testCancellingMatrixComparisonDoesNotReplaceTheSelectedSavedMatrix() {
        val matrix = retainedDistanceMatrix()
        withWindow { window ->
            interact { testActions.matrix(matrix.receipt) }
            val selected = window.contentManager.selectedContent
            val intercepted = CompletableDeferred<Unit>()
            select("Compare Sarga Test Results", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertFalse(labels.any { it.startsWith("${matrix.receipt.receiptId} ·") })
                intercepted.complete(Unit)
                labels.first()
            }
            checkNotNull(findButton(checkNotNull(selected).component, "Compare Saved Matrices")).doClick()
            interact(8_000) { intercepted.await() }
            assertSame(selected, window.contentManager.selectedContent)
        }
    }

    fun testMatrixComparisonRequiresTheRetainedReceiptsOwningTarget() {
        val matrix = retainedDistanceMatrix()
        val native = checkNotNull(matrix.failed.native).copy(matrixReceipt = matrix.receipt.copy(target = null))
        val cell = matrix.failed.copy(native = native)
        verifyFailure("The saved test result does not identify a target.") {
            testActions.contextual("test.compare", testCandidate(matrix.target, result = cell))
        }
    }

    fun testDeclinedRetryFromTheSavedMatrixKeepsTheOriginalReceiptAndCell() {
        val matrix = retainedDistanceMatrix()
        val opened = activateMatrixTarget(matrix)
        val native = checkNotNull(matrix.failed.native)
        select("Saved Sarga Test Matrix") { labels ->
            labels.single { it.startsWith("${matrix.receipt.receiptId} ·") }
        }
        select("Retry Sarga Test Cell") { labels ->
            assertTrue(labels.none { it.startsWith("correct-distance ·") })
            labels.single { it.startsWith("${matrix.failed.test.id} · ${matrix.failed.destination.id}") }
        }
        val prompts = mutableListOf<String>()
        val dialog =
            TestDialogManager.setTestDialog { message ->
                prompts += message
                Messages.NO
            }
        try {
            interact { testActions.retry(opened) }
        } finally {
            TestDialogManager.setTestDialog(dialog)
        }
        val review = prompts.single()
        assertTrue(review.startsWith("Retry this Sarga test cell?"))
        assertTrue(review.contains(native.cellId))
        assertTrue(review.contains("${matrix.receipt.receiptId} · ${matrix.receipt.identity}"))
        assertTrue(review.contains(checkNotNull(matrix.failed.build).identity))
    }

    fun testCancellingAMatrixSelectionSkipsRetryCellAndApproval() {
        val matrix = retainedDistanceMatrix()
        val opened = activateMatrixTarget(matrix)
        select("Saved Sarga Test Matrix", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("${matrix.receipt.receiptId} ·") }
        }
        val reject = TestDialogManager.setTestDialog { message -> error("Unexpected retry approval: $message") }
        try {
            interact { testActions.retry(opened) }
        } finally {
            TestDialogManager.setTestDialog(reject)
        }
    }

    fun testSuiteReviewKeepsItsExactDeclaredCasesAndCanDeclineAllOfThem() {
        val matrix = retainedDistanceMatrix()
        val base = reviewedDistanceCase(matrix)
        val selected = checkNotNull(base.workflow?.test)
        val cases =
            interact { IntellijTestSelection(requests).catalogue(matrix.target, checkNotNull(selected.build).build) }
                .filter { it.suite == selected.test.suite }
        assertTrue(cases.size >= 2)
        for (case in cases) {
            select("Review Sarga Test Cell") { labels ->
                labels.single { it.contains(matrix.failed.destination.id) }
            }
        }
        val prompts = mutableListOf<String>()
        val original =
            TestDialogManager.setTestDialog { message ->
                prompts += message
                Messages.NO
            }
        try {
            val suite = testCandidate(matrix.target, test = selected.copy(suite = true))
            interact { testActions.contextual("test.run-suite", suite) }
        } finally {
            TestDialogManager.setTestDialog(original)
        }
        assertEquals(cases.map { "${it.suite} · ${it.id}" }, prompts.map { it.lines()[1] })
        for (prompt in prompts) {
            assertTrue(prompt.contains(checkNotNull(matrix.failed.build).identity))
            assertTrue(prompt.contains(matrix.failed.destination.id))
        }
    }

    fun testCancellingTestDiscoverySourceDoesNotRequestAnyTestReview() {
        val matrix = retainedDistanceMatrix()
        val opened = activateMatrixTarget(matrix)
        select("Sarga Test Discovery Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertTrue(labels.any { it.endsWith(checkNotNull(matrix.failed.build).uri.toString()) })
            labels.single { it == "Project tests" }
        }
        val reject = TestDialogManager.setTestDialog { message -> error("Unexpected test approval: $message") }
        try {
            interact { testActions.run(opened) }
        } finally {
            TestDialogManager.setTestDialog(reject)
        }
    }

    fun testSavedBuildDiscoveryListsExactlyItsOwnCasesBeforeReviewingAnyCell() {
        val matrix = retainedDistanceMatrix()
        val file = activateMatrixTarget(matrix)
        val build = checkNotNull(matrix.failed.build)
        val own = interact { IntellijTestSelection(requests).catalogue(matrix.target, build) }
        assertTrue(own.isNotEmpty())
        select("Sarga Test Discovery Source") { labels -> labels.single { it.endsWith(build.uri.toString()) } }
        select("Sarga Test Case", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(own.map { "${it.suite} · ${it.id}" }, labels)
            labels.single { it.endsWith(" · ${matrix.failed.test.id}") }
        }
        noApproval { interact { testActions.run(file) } }
    }

    fun testDirectTestDiscoveryUsesTheWorkspaceCatalogueInsteadOfTheSavedBuild() {
        val matrix = retainedDistanceMatrix()
        val file = activateMatrixTarget(matrix)
        val registered = interact { IntellijTestSelection(requests).catalogue(matrix.target, null) }
        assertTrue("The retained Distance workspace declares tests", registered.isNotEmpty())
        select("Sarga Test Discovery Source") { labels -> labels.single { it == "Project tests" } }
        select("Sarga Test Case", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(registered.map { "${it.suite} · ${it.id}" }, labels)
            labels.first()
        }
        noApproval { interact { testActions.run(file) } }
    }

    fun testPreparingASavedCellPreservesTheExactPublishedRequestParts() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        val native = checkNotNull(selected.native)
        val current = native.cellChoices.filter { it.availability == "supported" && it.prerequisites.isEmpty() }
        assertTrue(current.isNotEmpty())
        val service = IntellijTestSelection(requests)
        for (admitted in current) {
            val label =
                "${admitted.toolchainId} · ${admitted.evidenceMode} · ${admitted.roleIds.joinToString()} · " +
                    "${admitted.destinationId} · ${admitted.abi}"
            select("Review Sarga Test Cell") { labels -> labels.single { it == label } }
            val reviewed = checkNotNull(interact { service.prepare(selected, build) })
            assertEquals(selected, reviewed.test)
            assertEquals(build, reviewed.build)
            assertEquals(admitted, reviewed.choice)
            assertEquals(listOf(native.destinations.single { it.id == admitted.destinationId }), reviewed.destinations)
        }
    }

    fun testNativeChoiceWithoutASupportedCellReportsTheExactSdkPrerequisite() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        val native = checkNotNull(selected.native)
        val choice = native.cellChoices.first { it.availability == "supported" }
        val issues =
            listOf(
                Diagnostic(
                    "TEST_TOOLCHAIN_UNAVAILABLE",
                    "error",
                    "The reviewed SDK toolchain revision is unavailable.",
                    null,
                    null,
                    null,
                ),
                Diagnostic("TEST_STALE_BUILD", "error", "The selected archive has been replaced.", null, null, null),
                Diagnostic(
                    "TEST_DESTINATION_MOVED",
                    "error",
                    "The reviewed device is no longer connected.",
                    null,
                    null,
                    null,
                ),
                Diagnostic(
                    "TEST_ROLE_UNAVAILABLE",
                    "error",
                    "The selected runtime role is unavailable.",
                    null,
                    null,
                    null,
                ),
            )
        for (issue in issues) {
            for (state in listOf("supported", "missingPrerequisites", "unsupported")) {
                val changed =
                    selected.copy(
                        native =
                            native.copy(
                                cellChoices = listOf(choice.copy(availability = state, prerequisites = listOf(issue))),
                            ),
                    )
                verifyFailure(issue.message) { IntellijTestSelection(requests).prepare(changed, build) }
            }
        }
        for (choices in listOf(
            emptyList(),
            listOf(choice.copy(availability = "unsupported", prerequisites = emptyList())),
        )) {
            val changed = selected.copy(native = native.copy(cellChoices = choices))
            verifyFailure("Sarga reported no qualified cell for this test and build.") {
                IntellijTestSelection(requests).prepare(changed, build)
            }
        }
    }

    fun testNativePickerExcludesABlockedCellEvenWhenAnotherCellIsSupported() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        val native = checkNotNull(selected.native)
        val supported = native.cellChoices.first { it.availability == "supported" && it.prerequisites.isEmpty() }
        val blocked =
            supported.copy(
                choiceId = "retired-cell",
                toolchainId = "prior-toolchain",
                availability = "missingPrerequisites",
                prerequisites =
                    listOf(
                        Diagnostic("TEST_STALE_TOOLCHAIN", "error", "Use the installed toolchain.", null, null, null),
                    ),
            )
        val pick = selected.copy(native = native.copy(cellChoices = listOf(blocked, supported)))
        select("Review Sarga Test Cell") { labels ->
            assertFalse(labels.any { it.contains(blocked.toolchainId) })
            labels.single()
        }
        val reviewed = checkNotNull(interact { IntellijTestSelection(requests).prepare(pick, build) })
        assertEquals(supported, reviewed.choice)
        assertEquals(build, reviewed.build)
    }

    fun testNativeCaseRequiresItsCatalogueDataWhenASavedBuildWasSelected() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        verifyFailure("The selected build does not declare this test case.") {
            IntellijTestSelection(requests).prepare(selected.copy(native = null), build)
        }
    }

    fun testEligibleBuildPickerDoesNotOfferAnUnrelatedArchiveOrAStaleReceipt() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        val native = checkNotNull(selected.native)
        val service = IntellijTestSelection(requests)
        val eligible = selected.copy(native = native.copy(eligibleBuildIds = listOf(checkNotNull(build.receiptId))))
        select("Sarga Test Build", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("${build.receiptId} · ${build.identity}"), labels)
            labels.single()
        }
        noApproval { assertNull(interact { service.prepare(eligible, null) }) }
        for (stale in listOf(
            "previous-distance-build",
            "other-workspace-build",
            matrix.receipt.receiptId.orEmpty() + ".invalid",
        )) {
            val unrelated = selected.copy(native = native.copy(eligibleBuildIds = listOf(stale)))
            verifyFailure(
                "Sarga reported no current build receipt eligible for this test.",
            ) { service.prepare(unrelated, null) }
        }
    }

    fun testChoosingAnEligibleBuildRefreshesItsCaseBeforeOpeningTheNativeCellPicker() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        val native = checkNotNull(selected.native)
        val eligibility = listOf(checkNotNull(build.receiptId))
        val selectedFromWorkspace = selected.copy(native = native.copy(eligibleBuildIds = eligibility))
        select("Sarga Test Build") { labels -> labels.single { it.startsWith("${build.receiptId} ·") } }
        select("Review Sarga Test Cell") { labels -> labels.first() }
        val reviewed = checkNotNull(interact { IntellijTestSelection(requests).prepare(selectedFromWorkspace, null) })
        assertEquals(selected, reviewed.test)
        assertEquals(build, reviewed.build)
        assertNotNull(reviewed.choice)
    }

    fun testChoosingABuildThatNeverDeclaredTheCaseReportsTheCurrentCatalogue() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val selected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        val native = checkNotNull(selected.native)
        for ((id, suite) in listOf("retired-case" to selected.suite, selected.id to "old-suite")) {
            val removed =
                selected.copy(
                    id = id,
                    suite = suite,
                    native = native.copy(eligibleBuildIds = listOf(checkNotNull(build.receiptId))),
                )
            select("Sarga Test Build") { labels -> labels.single { it.startsWith("${build.receiptId} ·") } }
            verifyFailure("The selected build does not declare this test case.") {
                IntellijTestSelection(requests).prepare(removed, null)
            }
        }
    }

    fun testDeclaredGradleCaseDoesNotChooseANativeBuild() {
        val matrix = retainedDistanceMatrix()
        val sample = matrix.failed.test.copy(native = null)
        val service = IntellijTestSelection(requests)
        for (task in listOf(":smokeTest", ":course:verifyDistances", ":course:smoke", ":check")) {
            val case = sample.copy(gradleTask = task)
            val reviewed = checkNotNull(interact { service.prepare(case, null) })
            assertEquals(case, reviewed.test)
            assertNull(reviewed.build)
            assertNull(reviewed.choice)
            assertEmpty(reviewed.destinations)
        }
    }

    fun testCompletedOrUnrecognizedRetainedCellCannotRequestRetryApproval() {
        val matrix = retainedDistanceMatrix()
        for (status in listOf("passed", "error", "running", "queued", "unknown", "")) {
            val result = matrix.failed.copy(status = status)
            noApproval {
                verifyFailure("Select a failed or interrupted Sarga test cell.") {
                    testActions.contextual("test.retry", testCandidate(matrix.target, result = result))
                }
            }
        }
    }

    fun testEverySupportedInterruptedResultRetainsItsMatrixAndDestinationAtRetryReview() {
        val matrix = retainedDistanceMatrix()
        val saved = checkNotNull(matrix.failed.native)
        for (status in listOf("failed", "skipped", "cancelled", "not-run", "unreported", "observed")) {
            val result = matrix.failed.copy(status = status)
            val reviewed = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { prompt ->
                    reviewed += prompt
                    Messages.NO
                }
            try {
                interact { testActions.contextual("test.retry", testCandidate(matrix.target, result = result)) }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            val detail = reviewed.single().lines()
            assertTrue(
                detail.containsAll(
                    listOf(
                        "Retry this Sarga test cell?",
                        result.test.id,
                        result.destination.id,
                        saved.cellId,
                        saved.selectionRevision,
                        "Matrix · ${matrix.receipt.receiptId} · ${matrix.receipt.identity}",
                    ),
                ),
            )
        }
    }

    fun testCancelledRetryCellPickerLeavesTheMatrixAndAllItsEvidenceUntouched() {
        val matrix = retainedDistanceMatrix()
        val opened = activateMatrixTarget(matrix)
        val baseline =
            interact {
                readSavedArtefacts(
                    requests,
                    matrix.target,
                    "sarga-test-matrix",
                )
            }.map { it.ref }.toSet()
        select("Saved Sarga Test Matrix") { labels ->
            labels.single { it.startsWith("${matrix.receipt.receiptId} ·") }
        }
        select("Retry Sarga Test Cell", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("${matrix.failed.test.id} · ${matrix.failed.destination.id}") }
        }
        noApproval { interact { testActions.retry(opened) } }
        assertEquals(
            baseline,
            interact {
                readSavedArtefacts(requests, matrix.target, "sarga-test-matrix")
            }.map { it.ref }.toSet(),
        )
    }

    fun testContextualRetryUsesTheExactLegacyResultWithoutInventingNativePins() {
        val matrix = retainedDistanceMatrix()
        val result = matrix.failed.copy(native = null, build = null)
        val observed = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { prompt ->
                observed += prompt
                Messages.NO
            }
        try {
            interact { testActions.contextual("test.retry", testCandidate(matrix.target, result = result)) }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        assertEquals(
            listOf("Retry this Sarga test cell?", result.test.id, result.destination.id),
            observed.single().lines(),
        )
    }

    fun testSavedCellLogActionOpensOnlyTheRecordedPathsInTheRunConsole() {
        val matrix = retainedDistanceMatrix()
        val logUris = checkNotNull(matrix.failed.native).logs
        assertTrue(logUris.isNotEmpty())
        val captured = CompletableDeferred<RunContentDescriptor>()
        captureRunConsoles { captured.complete(it) }
        withWindow { window ->
            interact { testActions.contextual("test.results", testCandidate(matrix.target, result = matrix.failed)) }
            val tab = checkNotNull(window.contentManager.selectedContent)
            val logs = checkNotNull(findButton(tab.component, "View Test Logs"))
            logs.doClick(0)
            val console = interact(8_000) { captured.await() }
            val output = console.executionConsole as ConsoleViewImpl
            output.flushDeferredText()
            assertEquals("Sarga Test Logs · ${matrix.failed.test.id}", console.displayName)
            assertEquals(
                logUris.map { it.toString() },
                checkNotNull(output.editor)
                    .document.text
                    .trim()
                    .lines(),
            )
            assertSame(tab, window.contentManager.selectedContent)
        }
    }

    fun testLegacyResultShowsTheKnownStatusWithoutInventingDurationOrConsoleLinks() {
        val matrix = retainedDistanceMatrix()
        val result =
            matrix.failed.copy(
                native = null,
                duration = null,
                build = null,
                diagnostics = emptyList(),
                evidence = emptyList(),
            )
        withWindow { window ->
            interact { testActions.contextual("test.results", testCandidate(matrix.target, result = result)) }
            val details = testDetails(window, "Sarga Test Result").trim().lines()
            assertEquals(
                listOf("${result.test.suite} · ${result.test.id} · ${result.destination.id} · ${result.status}"),
                details,
            )
            val panel = checkNotNull(window.contentManager.selectedContent).component
            assertNull(findButton(panel, "View Test Logs"))
        }
    }

    fun testCompareFallsBackToTheExactSavedNativeEvidenceWhenThereIsNoMatrix() {
        val matrix = retainedDistanceMatrix()
        val result =
            matrix.failed.copy(
                native = checkNotNull(matrix.failed.native).copy(matrixReceipt = null),
                evidence = listOf(matrix.receipt),
            )
        select("Compare Sarga Test Results", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertFalse(labels.any { it.startsWith("${matrix.receipt.receiptId} ·") })
            labels.first()
        }
        noApproval {
            interact {
                testActions.contextual(
                    "test.compare",
                    testCandidate(matrix.target, result = result),
                )
            }
        }
    }

    fun testRunCaseMenuRejectsAMissingExactTestSelection() {
        val matrix = retainedDistanceMatrix()
        noApproval {
            for (action in listOf("test.run-case", "test.run-suite")) {
                verifyFailure("Select the exact test case or suite.") {
                    testActions.contextual(action, testCandidate(matrix.target))
                }
            }
        }
    }

    fun testGlobalRunTargetActionCannotChooseAnUnrelatedProject() {
        val matrix = retainedDistanceMatrix()
        noApproval {
            verifyFailure("Select the exact Sarga test target.") {
                testActions.contextual("test.run", testCandidate(matrix.target).copy(target = null))
            }
        }
    }

    fun testDeclinedGlobalTestActionPreservesTheDeclaredBuildAndDoesNotRunTheCase() {
        val matrix = retainedDistanceMatrix()
        val build = checkNotNull(matrix.failed.build)
        val expected = checkNotNull(reviewedDistanceCase(matrix).workflow?.test).test
        select("Sarga Test Discovery Source") { labels -> labels.single { it == "${build.format} · ${build.uri}" } }
        select("Sarga Test Case") { labels -> labels.single { it == "${expected.suite} · ${expected.id}" } }
        select("Review Sarga Test Cell") { labels -> labels.first() }
        val reviews = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { prompt ->
                reviews += prompt
                Messages.NO
            }
        try {
            interact { testActions.contextual("test.run", testCandidate(matrix.target)) }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        val review = reviews.single().lines()
        assertTrue(
            review.containsAll(listOf("Run this Sarga test?", "${expected.suite} · ${expected.id}", build.identity)),
        )
        assertTrue(review.any { it.contains(matrix.failed.destination.id) })
    }

    fun testSelectedMatrixComparisonShowsTheSdkDifferencesForTwoVerifiedReceipts() {
        val matrix = retainedDistanceMatrix()
        val receipts = interact { readSavedArtefacts(requests, matrix.target, "sarga-test-matrix") }
        val originalId = "e490f23f-5270-4cfd-bdf9-aa9e663adbb6.matrix"
        val earlier = receipts.single { it.isAvailable() && it.ref.receiptId == originalId }.ref
        val expected =
            interact {
                requests.query<ComparisonView>(
                    ResultComparison(matrix.receipt, earlier, "test"),
                    SargaWorkflowServer::compareTests,
                )
            }
        assertEquals(matrix.receipt, expected.before)
        assertEquals(earlier, expected.after)
        withWindow { window ->
            select("Compare Sarga Test Results") { labels ->
                assertFalse(labels.any { it.startsWith("${matrix.receipt.receiptId} ·") })
                labels.single { it.startsWith("$originalId ·") }
            }
            interact { testActions.contextual("test.compare", testCandidate(matrix.target, result = matrix.failed)) }
            val details = testDetails(window, "Sarga Test Comparison").lines()
            assertTrue(details.contains("Before · ${matrix.receipt.receiptId}"))
            assertTrue(details.contains("After · $originalId"))
            assertTrue(details.containsAll(expected.differences.map { (field, value) -> "$field · $value" }))
            assertTrue(details.containsAll(expected.diagnostics.map(Diagnostic::description)))
        }
    }

    fun testFileRunCanCancelAtDiscoveryWithoutOpeningTheTestRunner() {
        val matrix = retainedDistanceMatrix()
        val file = activateMatrixTarget(matrix)
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        select("Sarga Test Discovery Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it == "Project tests" }
        }
        noApproval { interact { testActions.run(file) } }
        assertEmpty(consoles)
    }

    fun testCurrentConsoleReportsCanRetryTheExactFailedCellWithoutOpeningTheSavedMatrixPicker() {
        val matrix = retainedDistanceMatrix()
        val file = activateMatrixTarget(matrix)
        val result = matrix.failed
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        val request =
            TestRunRequest(
                listOf(result.test),
                result.build,
                listOf(result.destination),
                ActionGrant(
                    matrix.target.workspace,
                    "testing.run",
                    true,
                    matrix.target.graphFingerprint,
                    "Review the retained distance case",
                ),
            )
        val snapshot = TestRunResult("last-distance-result", request, listOf(result), emptyList())
        interact { testActions.show(result.test, request.destinations, snapshot, retry = null) }
        select("Retry Sarga Test Cell", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("${result.test.id} · ${result.destination.id}") }
        }
        noApproval { interact { testActions.retry(file) } }
        assertEquals(1, consoles.size)
    }

    private fun noApproval(action: () -> Unit) {
        val prior = TestDialogManager.setTestDialog { detail -> error("Unexpected review or action: $detail") }
        try {
            action()
        } finally {
            TestDialogManager.setTestDialog(prior)
        }
    }

    private fun activateMatrixTarget(matrix: RetainedDistanceMatrix): VirtualFile {
        val root = matrix.target.workspace.root
        val snapshot = interact { requests.read { it.openProject(OpenProject(root)) } }
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(root, snapshot.copy(active = matrix.target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        return checkNotNull(VfsUtil.findFile(Path.of(root), true))
    }

    private fun reviewedDistanceCase(matrix: RetainedDistanceMatrix): IntellijActionCandidate {
        val build = checkNotNull(matrix.failed.build)
        val discovered =
            interact { IntellijTestSelection(requests).catalogue(matrix.target, build) }
                .single { it.id == matrix.failed.test.id }
        return testCandidate(
            matrix.target,
            test = IntellijContextTestSelection(discovered, TestBuildSelection(matrix.target, build)),
        )
    }

    private fun testCandidate(
        target: TargetRef,
        test: IntellijContextTestSelection? = null,
        result: TestCaseResult? = null,
    ): IntellijActionCandidate {
        val workflow =
            IntellijWorkflowChoice(
                null,
                null,
                null,
                null,
                test,
                result,
                null,
                null,
                null,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                null,
                null,
            )
        return IntellijActionCandidate(
            "Distance test",
            target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            workflow,
            null,
        )
    }

    private fun retainedDistanceMatrix(): RetainedDistanceMatrix {
        val root = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val expected = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_MATRIX"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val receipt =
            interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
                .single { it.isAvailable() && it.ref.receiptId == expected }
                .ref
        val cells = interact { requests.query<List<TestCaseResult>>(receipt, SargaWorkflowServer::retainedTests) }
        val failed = cells.single { it.test.id == "incorrect-distance" && it.status == "failed" }
        return RetainedDistanceMatrix(target, receipt, failed)
    }

    private fun verifyFailure(
        expected: String,
        execute: suspend () -> Unit,
    ) {
        val actual = interact { runCatching { execute() }.exceptionOrNull() }
        assertEquals(expected, actual?.message)
    }

    private fun awaitTestDetails(
        window: ToolWindow,
        heading: String,
    ): String =
        interact(15_000) {
            withTimeout(12_000) {
                while (withContext(
                        Dispatchers.EDT,
                    ) { window.contentManager.selectedContent?.displayName != heading }
                ) {
                    delay(25)
                }
                withContext(Dispatchers.EDT) { testDetails(window, heading) }
            }
        }

    private fun testDetails(
        window: ToolWindow,
        heading: String,
    ): String {
        val tab = checkNotNull(window.contentManager.selectedContent)
        assertEquals(heading, tab.displayName)
        val text = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
        assertFalse(text.isEditable)
        return text.text
    }

    private data class RetainedDistanceMatrix(
        val target: TargetRef,
        val receipt: ArtefactRef,
        val failed: TestCaseResult,
    )

    private suspend fun currentComparison(window: ToolWindow): String? =
        withContext(Dispatchers.EDT) {
            val result = window.contentManager.selectedContent?.takeIf { it.displayName == "Sarga Test Comparison" }
            result?.let { UIUtil.findComponentOfType(it.component, JBTextArea::class.java)?.text }
        }

    private fun findButton(
        component: Component,
        label: String,
    ): JButton? {
        if (component is JButton && component.text == label) return component
        return (component as? Container)?.components?.firstNotNullOfOrNull { findButton(it, label) }
    }

    private fun withWindow(use: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            use(window)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private inline fun <reified T> readEvidence(path: Path): T =
        decode(JsonParser.parseString(Files.readString(path)).asJsonObject.get("value"))
}
