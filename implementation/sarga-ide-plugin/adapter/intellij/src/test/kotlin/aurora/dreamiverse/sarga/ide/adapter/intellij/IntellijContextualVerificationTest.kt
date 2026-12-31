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
            assertTrue(currentTestRunText(project).contains(left.ref.identity))
            select(
                "Compare Sarga Test Results",
            ) { labels -> labels.single { it.startsWith(right.ref.receiptId.orEmpty()) } }
            testRunButton(project, "Compare Saved Results").doClick(0)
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
        withWindow {
            interact { testActions.matrix(matrix.receipt) }
            val panel = currentTestRunText(project)
            assertTrue(panel.contains("Matrix · ${matrix.receipt.receiptId} · ${matrix.receipt.identity}"))
            assertTrue(panel.contains("${matrix.failed.test.id} · ${matrix.failed.destination.id}"))
            assertFalse(panel.contains("correct-distance · " + matrix.failed.destination.id + " · passed"))
            assertTrue(testRunButton(project, "Retry").isEnabled)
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
        withWindow {
            interact { testActions.matrix(badDigest) }
            val details = currentTestRunText(project)
            assertTrue(details.contains("Matrix · ${badDigest.receiptId} · ${badDigest.identity}"))
            assertTrue(details.trim().lineSequence().count() >= 2)
            assertFalse(testRunButtons(project).any { it.text == "Retry" })
            assertTrue(testRunButton(project, "Compare Saved Results").isEnabled)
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

    fun testMatrixComparisonRequiresTheRetainedReceiptsOwningTarget() {
        val matrix = retainedDistanceMatrix()
        val native = checkNotNull(matrix.failed.native).copy(matrixReceipt = matrix.receipt.copy(target = null))
        val cell = matrix.failed.copy(native = native)
        verifyFailure("The saved test result does not identify a target.") {
            testActions.contextual("test.compare", testCandidate(matrix.target, result = cell))
        }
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

    private fun noApproval(action: () -> Unit) {
        val prior = TestDialogManager.setTestDialog { detail -> error("Unexpected review or action: $detail") }
        try {
            action()
        } finally {
            TestDialogManager.setTestDialog(prior)
        }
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
