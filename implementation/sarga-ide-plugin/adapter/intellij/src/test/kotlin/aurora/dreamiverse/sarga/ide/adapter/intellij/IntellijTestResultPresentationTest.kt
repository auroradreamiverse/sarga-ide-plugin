package aurora.dreamiverse.sarga.ide.adapter.intellij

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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.time.Duration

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

    fun testNativeFailureShowsTheExactMatrixBuildAssertionsLogAndSourceInSargaRun() {
        val source = SourceSpan(URI("file:///course/src/Beacon.sarga"), 9, Range(0, 10))
        val failed = exact.copy(test = test.copy(source = source))
        open("test.results", failed)
        val text = currentTestRunText(project)
        assertTrue(text.contains("position-client · selection-r9"))
        assertTrue(text.contains("course-matrix-9"))
        assertTrue(text.contains("course-build-9"))
        assertTrue(text.contains("position · x = 30"))
        assertTrue(text.contains(log.toString()))
        assertTrue(text.contains("PT0.212S"))
        assertTrue(text.contains("The beacon moved"))
        assertTrue(text.contains("beacon-assertion-9"))
        assertTrue(testRunButton(project, "Open Source").isEnabled)
        assertTrue(testRunButton(project, "Retry").isEnabled)
        assertTrue(testRunButton(project, "View Test Logs").isEnabled)
    }

    fun testSuccessfulStandaloneResultDoesNotExposeRetryOrInventNativeEvidence() {
        open(
            "test.results",
            exact.copy(status = "passed", duration = null, native = null, build = null, evidence = emptyList()),
        )
        val text = currentTestRunText(project)
        assertTrue(text.contains("passed"))
        assertFalse(text.contains("Duration"))
        assertFalse(text.contains("Matrix ·"))
        assertFalse(testRunButtons(project).any { it.text == "Retry" || it.text == "View Test Logs" })
    }

    fun testRetryFromTheSargaRunEditorReviewsTheOriginalCell() {
        open("test.retry", exact)
        var reviewed = false
        val before =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.contains("position-client"))
                assertTrue(message.contains(build.identity))
                assertTrue(message.contains(destination.id))
                reviewed = true
                Messages.NO
            }
        try {
            testRunButton(project, "Retry").doClick(0)
            interact { withTimeout(5_000) { while (!reviewed) delay(10) } }
            assertTrue(currentTestRunText(project).contains("The beacon moved"))
        } finally {
            TestDialogManager.setTestDialog(before)
        }
    }

    private fun open(
        action: String,
        result: TestCaseResult,
    ) {
        val candidate =
            IntellijActionCandidate(
                "test result",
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
                IntellijWorkflowChoice(
                    null,
                    null,
                    null,
                    null,
                    null,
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
        interact { testing.contextual(action, candidate) }
        UIUtil.dispatchAllInvocationEvents()
    }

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
}
