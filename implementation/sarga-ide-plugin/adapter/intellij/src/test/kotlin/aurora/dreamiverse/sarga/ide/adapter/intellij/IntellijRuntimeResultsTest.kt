package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import java.net.URI
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode

class IntellijRuntimeResultsTest : BasePlatformTestCase() {
    private val worker = CoroutineScope(Dispatchers.Default)
    private val root = URI("file:///course/")
    private val target =
        TargetRef(
            WorkspaceRef("course", root, 6),
            ":course",
            "editor",
            "sarga-main",
            "course-graph",
            SourceDialect.KOTLIN,
        )
    private val build = receipt("Course.app", "desktop-packaged")
    private val run = RunRef("run-42", build, "desktop-packaged", "editor", "542", nativeOperationId = "operation-42")

    override fun tearDown() {
        try {
            worker.cancel()
        } finally {
            super.tearDown()
        }
    }

    fun testRunResultsOnlyKeepExactTargetReceiptsAndDoNotFollowAForeignOperation() =
        withResults { window ->
            val trace = receipt("world.trace", "trace-42")
            val log = receipt("Course.log", "log-42")
            val foreign = receipt("server.trace", "server-43").copy(target = target.copy(target = "server"))
            val unavailable = receipt("pending.trace", "pending-42").copy(receiptId = null)
            val evidence =
                IntellijContextRunResults(
                    "operation-43",
                    OperationPhase.CANCELLED,
                    listOf(trace, trace, foreign, unavailable),
                    listOf(log),
                    emptyList(),
                    false,
                )
            present(run, evidence)
            assertEquals("Sarga Run Results · editor", window.contentManager.selectedContent?.displayName)
            assertEquals(setOf(trace, log), displayedReceipts(window).toSet())
            val description = description(window)
            assertTrue(description.contains("Status · cancelled"))
            assertTrue(description.contains("Sarga did not report a separate native operation for this role."))
            assertFalse(description.contains("operation-43"))
            assertFalse(description.contains("Shared logs"))
        }

    fun testRunResultsKeepPartialOutputsAndExplainUnattributedSharedLogs() =
        withResults { window ->
            val trace = receipt("world.trace", "trace-42")
            val lateLog = root.resolve("logs/Course-live.log")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.FAILED,
                    listOf(trace),
                    emptyList(),
                    listOf(lateLog, lateLog),
                    true,
                )
            present(run, evidence)
            val panel = checkNotNull(window.contentManager.selectedContent).component
            assertEquals(listOf(trace), displayedReceipts(window))
            assertTrue(description(window).contains("Status · failed"))
            assertTrue(description(window).contains("Sarga reported shared logs without a link to this role."))
            assertEquals(1, description(window).lineSequence().count { it == "Live log · $lateLog" })
            assertTrue(
                UIUtil
                    .findComponentsOfType(
                        panel,
                        JButton::class.java,
                    ).any { it.text == "View Run Logs" && it.isEnabled },
            )
        }

    fun testNoRetainedRunEvidenceShowsAnExplicitEmptyState() =
        withResults { window ->
            present(run, IntellijContextRunResults(null, null, emptyList(), emptyList(), emptyList(), false))
            assertTrue(displayedReceipts(window).isEmpty())
            assertTrue(description(window).contains("Sarga returned no retained outputs or logs for this role."))
            assertFalse(description(window).contains("Status ·"))
        }

    fun testRunResultsRejectAnUnboundBuildRatherThanOpeningAnotherTarget() =
        withResults { window ->
            val before = window.contentManager.contents.toList()
            val selected = window.contentManager.selectedContent
            val unbound = run.copy(build = build.copy(target = null))
            val failure =
                runCatching {
                    present(
                        unbound,
                        IntellijContextRunResults(null, null, emptyList(), emptyList(), emptyList(), false),
                    )
                }.exceptionOrNull()
            assertTrue(
                generateSequence(failure, Throwable::cause).any {
                    it.message ==
                        "Select the target that owns this run role."
                },
            )
            assertEquals(before, window.contentManager.contents.toList())
            assertSame(selected, window.contentManager.selectedContent)
        }

    private fun receipt(
        name: String,
        id: String,
    ): ArtefactRef =
        ArtefactRef(
            root.resolve("build/$name"),
            "sarga.artifact.uri",
            "digest-$id",
            target,
            "Course",
            null,
            receiptId = id,
        )

    private fun present(
        selected: RunRef,
        evidence: IntellijContextRunResults,
    ) {
        val inspection = IntellijRuntimeInspection(project.service(), project.service())
        PlatformTestUtil.waitForFuture(
            worker.future { inspection.showResults(selected, evidence, project.service()) },
            15_000,
        )
    }

    private fun displayedReceipts(window: ToolWindow): List<ArtefactRef> {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref }
    }

    private fun description(window: ToolWindow): String =
        checkNotNull(
            UIUtil.findComponentOfType(
                checkNotNull(window.contentManager.selectedContent).component,
                JBTextArea::class.java,
            ),
        ).text

    private fun withResults(exercise: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val current = windows.getToolWindow("Sarga")
        val window = current ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (current == null) windows.unregisterToolWindow("Sarga")
        }
    }
}
