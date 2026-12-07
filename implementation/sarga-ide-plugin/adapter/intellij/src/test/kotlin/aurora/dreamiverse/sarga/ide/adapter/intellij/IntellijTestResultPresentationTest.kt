package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestAssertion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.time.Duration
import javax.swing.JButton

internal class IntellijTestResultPresentationTest : IntellijSdkPlatformTestCase() {
    private val testing get() = project.service<IntellijTesting>()
    private val target =
        TargetRef(
            WorkspaceRef("course", URI("file:///course/"), 9),
            ":tests",
            "game",
            "sarga-main",
            "course-tests-r9",
            SourceDialect.KOTLIN,
        )
    private val role = "client"
    private val test = TestCaseRef("beacon-position", "CourseSmoke", target, listOf(role), null)
    private val destination =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "course-native"),
        )
    private val build = receipt("Course.app", "unreal.game.archive", "course-build-9")
    private val matrix = receipt("matrix.json", "sarga-test-matrix", "course-matrix-9")
    private val log = target.workspace.root.resolve("reports/Beacon.log")
    private val exact =
        TestCaseResult(
            test,
            null,
            destination,
            "failed",
            Duration.ofMillis(212),
            listOf(
                Diagnostic("TEST_CELL_FAILED", "error", "The beacon moved after opening the course.", null, null, null),
            ),
            listOf(receipt("position.json", "sarga.test.assertion", "beacon-assertion-9")),
            build = build,
            native =
                NativeTestCell(
                    "matrix-9",
                    "position-client",
                    "selection-r9",
                    role,
                    "editor",
                    null,
                    listOf(
                        NativeTestAssertion("world-ready", true, null),
                        NativeTestAssertion("position", false, "x = 30"),
                    ),
                    listOf(log),
                    matrix,
                ),
        )

    fun testNativeFailureShowsTheExactMatrixBuildAssertionsAndLog() =
        withWindow { window ->
            interact { testing.contextual("test.results", candidate(result = exact)) }
            val selected = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Test Result", selected.displayName)
            val text = checkNotNull(UIUtil.findComponentOfType(selected.component, JBTextArea::class.java))
            assertFalse(text.isEditable)
            assertTrue(
                text.text.lines().containsAll(
                    listOf(
                        "CourseSmoke · beacon-position · desktop-packaged · client · failed",
                        "Cell · position-client · selection-r9",
                        "Matrix · ${matrix.receiptId} · ${matrix.identity}",
                        "Build · ${build.receiptId} · ${build.identity}",
                        "Failed · position · x = 30",
                        "Log · $log",
                        "Duration · PT0.212S",
                    ),
                ),
            )
            assertTrue(text.text.contains("Passed · world-ready"))
            assertTrue(text.text.contains("TEST_CELL_FAILED"))
            assertTrue(text.text.contains("beacon-assertion-9"))
            assertEquals(
                "View Test Logs",
                UIUtil.findComponentsOfType(selected.component, JButton::class.java).single().text,
            )
        }

    fun testAnUnrecordedGradleOutcomeDoesNotOfferNativeLogsOrEvidence() =
        withWindow { window ->
            val result =
                exact.copy(
                    status = "passed",
                    duration = null,
                    diagnostics = emptyList(),
                    evidence = emptyList(),
                    build = null,
                    native = null,
                )
            interact { testing.contextual("test.results", candidate(result = result)) }
            val panel = checkNotNull(window.contentManager.selectedContent).component
            val text = checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java))
            assertEquals("CourseSmoke · beacon-position · desktop-packaged · passed", text.text)
            assertTrue(UIUtil.findComponentsOfType(panel, JButton::class.java).none { it.text == "View Test Logs" })
        }

    fun testResultComparisonRequiresARealSavedReceipt() {
        val result = exact.copy(evidence = emptyList(), native = null)
        val failure = interact { runCatching { testing.contextual("test.compare", candidate(result = result)) } }
        assertEquals("This cell has no saved result to compare.", failure.exceptionOrNull()?.message)
    }

    fun testCaseAndSuiteReviewRejectWrongScopeAndForeignBuild() {
        val case = IntellijContextTestSelection(test, suite = false)
        val mismatched =
            interact {
                runCatching { testing.contextual("test.run-suite", candidate(selection = case)) }
            }
        assertEquals("The selected test scope changed.", mismatched.exceptionOrNull()?.message)
        val other = target.copy(module = ":tools")
        val foreign = case.copy(build = TestBuildSelection(other, build.copy(target = other)))
        val wrongTarget =
            interact {
                runCatching { testing.contextual("test.run-case", candidate(selection = foreign)) }
            }
        assertEquals("The test build belongs to a different target.", wrongTarget.exceptionOrNull()?.message)
    }

    fun testDeclinedRetryShowsTheExactFailedCellAndBuild() =
        withWindow { window ->
            val before = window.contentManager.selectedContent
            var reviewed = false
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    assertTrue(detail.startsWith("Retry this Sarga test cell?"))
                    assertTrue(
                        detail.lines().containsAll(
                            listOf(
                                "beacon-position",
                                "desktop-packaged",
                                role,
                                "position-client",
                                "Matrix · ${matrix.receiptId} · ${matrix.identity}",
                                "selection-r9",
                                build.identity,
                            ),
                        ),
                    )
                    reviewed = true
                    Messages.NO
                }
            try {
                interact { testing.contextual("test.retry", candidate(result = exact)) }
                assertTrue(reviewed)
                assertSame(before, window.contentManager.selectedContent)
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        }

    fun testNativeConsoleShowsReportedDurationAndAssertionFailureForTheExactRole() {
        val root = reportedConsole(listOf(exact))
        val cell = root.children.single()
        assertTrue(cell.isDefect)
        assertFalse(cell.isInProgress)
        assertEquals("beacon-position · desktop-packaged · client", cell.name)
        assertEquals(212L, cell.duration)
        assertTrue(cell.errorMessage.orEmpty().contains("TEST_CELL_FAILED: The beacon moved after opening the course."))
    }

    fun testNativeConsoleKeepsSuccessfulAndFailedDestinationsSeparate() {
        val native = checkNotNull(exact.native)
        val server = destination.copy(id = "desktop-dedicated-server")
        val passed =
            exact.copy(
                destination = server,
                status = "passed",
                diagnostics = emptyList(),
                native =
                    native.copy(
                        cellId = "position-server",
                        roleId = "server",
                        assertions = listOf(NativeTestAssertion("position", true, "x = 0")),
                    ),
            )
        val cells = reportedConsole(listOf(exact, passed)).children.associateBy { it.name }
        assertEquals(2, cells.size)
        assertTrue(cells.getValue("beacon-position · desktop-packaged · client").isDefect)
        assertTrue(cells.getValue("beacon-position · desktop-dedicated-server · server").isPassed)
    }

    fun testNativeConsoleShowsADefaultFailureWhenTheSdkProvidesNoDiagnostic() {
        val cell = reportedConsole(listOf(exact.copy(diagnostics = emptyList()))).children.single()
        assertTrue(cell.isDefect)
        assertTrue(cell.errorMessage.orEmpty().contains("Sarga reported a failed assertion."))
    }

    fun testNativeConsoleDistinguishesInfrastructureErrorsFromAssertionFailures() {
        val broken =
            exact.copy(
                status = "error",
                diagnostics = emptyList(),
                native = null,
            )
        val cell = reportedConsole(listOf(broken)).children.single()
        assertTrue(cell.isDefect)
        assertTrue(cell.errorMessage.orEmpty().contains("Sarga reported a test infrastructure failure."))
        assertEquals("beacon-position · desktop-packaged", cell.name)
    }

    fun testNativeConsoleKeepsCancelledCellsInterrupted() {
        val cancelled = exact.copy(status = "cancelled", diagnostics = emptyList(), native = null)
        val cell = reportedConsole(listOf(cancelled)).children.single()
        assertTrue(cell.isInterrupted)
        assertFalse(cell.isPassed)
    }

    fun testNativeConsoleSeparatesSkippedAndObservedCellsFromPassingAssertions() {
        val skipped = exact.copy(status = "skipped", diagnostics = emptyList(), native = null)
        val observed = skipped.copy(status = "observed", destination = destination.copy(id = "desktop-observation"))
        val cells = reportedConsole(listOf(skipped, observed)).children
        assertEquals(
            listOf("beacon-position · desktop-packaged", "beacon-position · desktop-observation"),
            cells.map {
                it.name
            },
        )
        assertTrue(cells.all { it.isIgnored && !it.isPassed && !it.isInProgress })
    }

    fun testNativeConsolePreservesEveryReviewedDestinationWhenTheSdkReturnsNoCells() {
        val other = destination.copy(id = "desktop-cross-check")
        val root = reportedConsole(emptyList(), destinations = listOf(destination, other))
        assertEquals(
            listOf(
                "beacon-position · desktop-packaged",
                "beacon-position · desktop-cross-check",
            ),
            root.children.map {
                it.name
            },
        )
        assertTrue(root.children.all { it.isIgnored && !it.isPassed })
    }

    fun testEmptyGradleOutcomeRemainsUnreportedInTheLocalRunner() {
        val root = reportedConsole(emptyList(), destinations = emptyList())
        val child = root.children.single()
        assertEquals("beacon-position · Local Gradle", child.name)
        assertTrue(child.isIgnored)
        assertFalse(child.isPassed)
    }

    fun testRunnerKeepsTheAuthoredTestSourceAcrossNativeOutcomeUpdates() {
        val source = SourceSpan(target.workspace.root.resolve("src/test/sarga/Course.sarga"), 9, Range(48, 63))
        val declared = test.copy(source = source)
        val report = exact.copy(test = declared)
        val cell = reportedConsole(listOf(report), test = declared).children.single()
        assertEquals(source.uri.toString(), cell.locationUrl)
        assertTrue(cell.isDefect)
    }

    private fun reportedConsole(
        results: List<TestCaseResult>,
        destinations: List<RunDestination> = listOf(destination),
        test: TestCaseRef = this.test,
    ): SMTestProxy {
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        val request =
            TestRunRequest(
                listOf(test),
                results.firstOrNull()?.build,
                destinations,
                ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "Review CourseSmoke"),
            )
        val snapshot = TestRunResult("beacon-test-9", request, results, diagnostics = exact.diagnostics)
        interact { testing.show(test, destinations, snapshot, retry = null) }
        val console = consoles.single()
        assertEquals("Sarga Tests · ${test.suite}", console.displayName)
        val root = (console.executionConsole as SMTRunnerConsoleView).resultsViewer.testsRootNode
        assertFalse(root.isInProgress)
        return root
    }

    private fun candidate(
        result: TestCaseResult? = null,
        selection: IntellijContextTestSelection? = null,
    ) = IntellijActionCandidate(
        "Beacon position",
        target,
        null,
        destination,
        null,
        null,
        role,
        false,
        null,
        null,
        null,
        IntellijWorkflowChoice(
            null,
            null,
            null,
            null,
            selection,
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
        ),
        null,
    )

    private fun receipt(
        name: String,
        format: String,
        id: String,
    ) = ArtefactRef(
        target.workspace.root.resolve("reports/$name"),
        format,
        "digest-$id",
        target,
        "Course",
        null,
        receiptId = id,
    )

    private fun withWindow(exercise: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }
}
