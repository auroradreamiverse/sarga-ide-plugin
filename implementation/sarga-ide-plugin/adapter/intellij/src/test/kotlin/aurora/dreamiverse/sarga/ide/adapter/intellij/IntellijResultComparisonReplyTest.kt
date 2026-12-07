package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.chains.DiffRequestChain
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.merge.MergeRequest
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.testFramework.replaceService
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.awt.Window
import java.net.URI
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijResultComparisonReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijScopedResults>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val before = view("before", "frame-8", "before-r8")
    private val after = view("after", "frame-8", "after-r9")

    fun testComparedReceiptsShowTheExactVerifiedBeforeAndAfterInTheNativeDiffRequest() =
        withEvidenceWindow { window ->
            val sameUri = after.copy(ref = after.ref.copy(uri = before.ref.uri))
            val otherFormat = view("package", "package.app", "package-r9", format = "unreal.game.archive")
            val foreign = view("different-role", "frame-8", "foreign", owner = target.copy(target = "server"))
            val request = captureDiff()
            reopened(before)
            reopened(sameUri)
            present(window, before, sameUri, otherFormat, foreign)
            select("Compare Sarga Receipts") { labels ->
                assertEquals(listOf(IntellijResultRow(sameUri).toString()), labels)
                labels.single()
            }
            clickCompare(window)
            val shown = interact { withTimeout(12_000) { request.await() } }
            assertEquals("Compare Sarga Receipts", shown.title)
            assertEquals(listOf("before", "after"), shown.contentTitles)
            val documents = shown.contents.map { (it as DocumentContent).document.text }
            assertEquals(listOf(before, sameUri).map(IntellijEvidenceViews::describeReceipt), documents)
            assertEquals("Comparison Inputs", window.contentManager.selectedContent?.displayName)
        }

    fun testUnreceiptedLegacyComparisonUsesTheActualIdentityAsTheHeading() =
        withEvidenceWindow { window ->
            val first = before.copy(ref = before.ref.copy(receiptId = null))
            val second = after.copy(ref = after.ref.copy(receiptId = null))
            val request = captureDiff()
            reopened(first)
            reopened(second)
            present(window, first, second)
            select("Compare Sarga Receipts") { labels -> labels.single() }
            clickCompare(window)
            val shown = interact { withTimeout(12_000) { request.await() } }
            assertEquals(listOf(first.ref.identity, second.ref.identity), shown.contentTitles)
        }

    fun testComparisonRejectsReplacedBeforeOrAfterReceiptsBeforeShowingAnyDiff() =
        withEvidenceWindow { window ->
            val requested = captureDiff()
            present(window, before, after)
            val replacement = before.copy(ref = before.ref.copy(identity = "superseded"))
            reopened(replacement, expected = before.ref)
            assertEquals("Sarga returned a different receipt. Open Results again.", message(window))
            reopened(before)
            reopened(after.copy(ref = after.ref.copy(identity = "changed-after")), expected = after.ref)
            select("Compare Sarga Receipts") { it.single() }
            assertEquals("Sarga returned a different receipt. Open Results again.", message(window))
            assertFalse(requested.isCompleted)
        }

    fun testNoMatchingPeerReportsTheEmptyScopeAndDoesNotCompareForeignEvidence() =
        withEvidenceWindow { window ->
            val requested = captureDiff()
            val different = after.copy(ref = after.ref.copy(target = target.copy(module = ":tools")))
            reopened(before)
            present(window, before, different)
            assertEquals("Sarga returned no eligible selections.", message(window))
            assertFalse(requested.isCompleted)
        }

    fun testCancellingNativeCompareKeepsTheOriginalReceiptInTheResultsPanel() =
        withEvidenceWindow { window ->
            val requested = captureDiff()
            reopened(before)
            present(window, before, after)
            val done = CompletableDeferred<Unit>()
            select("Compare Sarga Receipts", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                done.complete(Unit)
                labels.single()
            }
            clickCompare(window)
            interact { withTimeout(12_000) { done.await() } }
            assertTrue(evidenceText(window, "Comparison Inputs").contains(before.ref.identity))
            assertFalse(requested.isCompleted)
        }

    private fun captureDiff(): CompletableDeferred<SimpleDiffRequest> {
        val requested = CompletableDeferred<SimpleDiffRequest>()
        val display =
            object : DiffManager() {
                override fun showDiff(
                    project: Project?,
                    request: DiffRequest,
                ) {
                    assertSame(this@IntellijResultComparisonReplyTest.project, project)
                    requested.complete(request as SimpleDiffRequest)
                }

                override fun showDiff(
                    project: Project?,
                    request: DiffRequest,
                    hints: DiffDialogHints,
                ) = showDiff(project, request)

                override fun showDiff(
                    project: Project?,
                    requests: DiffRequestChain,
                    hints: DiffDialogHints,
                ) {
                    error("Unexpected chain in receipt comparison")
                }

                override fun createRequestPanel(
                    project: Project?,
                    parent: Disposable,
                    window: Window?,
                ): DiffRequestPanel = error("Receipt comparison unexpectedly opened a panel")

                override fun showMerge(
                    project: Project?,
                    request: MergeRequest,
                ) {
                    error("Receipt comparison unexpectedly requested a merge")
                }
            }
        // Headless fixture captures the native request at the window presentation boundary.
        ApplicationManager.getApplication().replaceService(DiffManager::class.java, display, testRootDisposable)
        return requested
    }

    private fun present(
        window: ToolWindow,
        first: ArtefactView,
        vararg others: ArtefactView,
    ) {
        interact { controls.present("Comparison Inputs", listOf(first) + others) }
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        val node =
            root
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<DefaultMutableTreeNode>()
                .single { (it.userObject as? IntellijResultRow)?.artefact?.ref == first.ref }
        tree.selectionPath = TreePath(node.path)
    }

    private fun clickCompare(window: ToolWindow) {
        val content = checkNotNull(window.contentManager.selectedContent).component
        UIUtil
            .findComponentsOfType(content, JButton::class.java)
            .single {
                it.text ==
                    IntellijResultCommand.COMPARE.label
            }.doClick(0)
    }

    private fun message(window: ToolWindow): String {
        val shown = CompletableDeferred<String>()
        return withReview({ note ->
            shown.complete(note)
            Messages.OK
        }) {
            clickCompare(window)
            interact { withTimeout(12_000) { shown.await() } }
        }
    }

    private fun reopened(
        returned: ArtefactView,
        expected: ArtefactRef = returned.ref,
    ) {
        nativeReply("artefact", returned) { assertEquals(expected, decode<ArtefactRef>(it)) }
    }

    private fun view(
        id: String,
        path: String,
        digest: String,
        format: String = "png",
        owner: TargetRef = target,
    ): ArtefactView {
        val ref = ArtefactRef(workspace.root.resolve("products/$path"), format, digest, owner, null, null, id)
        return ArtefactView(ref, mapOf("availability" to "current"), emptyList(), emptyList(), null, false, emptyList())
    }
}
