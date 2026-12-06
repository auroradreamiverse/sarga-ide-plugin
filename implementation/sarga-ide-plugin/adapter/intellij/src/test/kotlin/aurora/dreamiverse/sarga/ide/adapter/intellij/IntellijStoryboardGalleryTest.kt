package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijStoryboardGalleryTest : IntellijSdkPlatformTestCase() {
    fun testProjectGalleryOpensTheExactArrivalShotWithItsAuthoredGroupAndCover() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_STORYBOARD_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(evidence.resolve("arrival-project.json"))
        val expected = readEvidence<StoryboardView>(evidence.resolve("arrival-board.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val live =
            interact { requests.projectStoryboards(IntellijProjectViewQuery(snapshot.workspace)) }
                .items
                .single { it.sdkIdentity?.id == expected.sdkIdentity?.id }
        val node = IntellijInventoryNode(snapshot.workspace.id, snapshot)
        val anchor = IntellijActionAnchor(null, node, snapshot.workspace)
        withWindow { window ->
            interact { project.service<IntellijMenuContext>().invoke(anchor, "storyboard.gallery") }
            val gallery = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Storyboards", gallery.displayName)
            val galleryText = details(window).text
            assertTrue(galleryText.contains(snapshot.workspace.root.toASCIIString()))
            assertTrue(galleryText.contains(live.revision))
            val cover = checkNotNull(live.thumbnail)
            val icon =
                interact(10_000) {
                    withTimeout(8_000) {
                        var thumbnail = currentThumbnail(window)
                        while (thumbnail == null) {
                            delay(25)
                            thumbnail = currentThumbnail(window)
                        }
                        thumbnail
                    }
                }
            assertEquals(Path.of(cover.uri), Path.of(icon.description))
            assertTrue(icon.iconWidth > 0)
            val selected = selectedItem(tree(window))
            interact { selected.actions.getValue("Open Storyboard")() }
            val expectedGroup = expected.groups.single { it.id == "arrival-pickups" }
            val pickup = expected.shots.single { it.id == "arrival-pickup" }
            val outline = tree(window)
            val group = selectTreeItem(outline, expectedGroup.title)
            assertTrue(details(window).text.contains(expectedGroup.description))
            assertTrue(details(window).text.contains("Parent · arrival-sequence"))
            val shotNode = selectTreeItem(outline, "${pickup.title} · ${pickup.id}")
            assertSame(group, shotNode.parent)
            assertTrue(details(window).text.contains("Reading order ${pickup.position}"))
            assertTrue(details(window).text.contains("course.png"))
            val board = interact { requests.query<StoryboardView>(live.board, SargaWorkflowServer::storyboard) }
            val subject =
                IntellijActionSubject(
                    evidence = IntellijEvidenceSelection(storyboard = StoryboardActionQuery(board.board, pickup.id)),
                )
            val context = interact { requests.actionContext(IntellijActionSelection(subject, snapshot.workspace)) }
            val choice =
                context.actions
                    .single { it.id == "storyboard.open-shot" }
                    .candidates
                    .single()
            interact {
                SargaWorkflowAction.dispatchContextual(project, anchor, "storyboard.open-shot", context.scope, choice)
            }
            assertEquals(pickup.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(pickup.id))
            assertFalse(details(window).isEditable)
        }
    }

    fun testSelectedHarbourShotProductionReviewKeepsItsExactSdkAction() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val source = environmentPath("SARGA_LSP_HARBOUR_PROJECT")
        val isolated = Files.createTempDirectory("sarga-intellij-harbour-shot-").toRealPath()
        try {
            copyFixtureInputs(source, isolated)
            verifyHarbourReview(importedProject(isolated, "Harbour storyboard"))
        } finally {
            isolated.toFile().deleteRecursively()
        }
    }

    fun testAnExactAuthoredSourceOpensDirectlyAndAChangedDigestLeavesAnEmptyGallery() {
        val evidence = environmentPath("SARGA_INTELLIJ_STORYBOARD_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(evidence.resolve("arrival-project.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val catalog = interact { requests.projectStoryboards(IntellijProjectViewQuery(snapshot.workspace)) }
        val board = catalog.items.single { it.title == "Arrival" }
        val identity = checkNotNull(board.sdkIdentity)
        val source = checkNotNull(identity.source)
        val actual = runSourceDigest(Files.readString(Path.of(source)))
        assertEquals(identity.sourceDigest, actual)
        val storyboards = project.service<IntellijStoryboards>()
        withWindow { window ->
            interact { storyboards.gallery(snapshot.workspace, source = source, sourceDigest = actual) }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(board.revision))

            val stale = runSourceDigest("a superseded board source")
            interact { storyboards.gallery(snapshot.workspace, source = source, sourceDigest = stale) }
            assertEquals("Sarga Storyboards", window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains("Sarga reported no storyboards for this selection."))
            assertEquals(0, (tree(window).model.root as DefaultMutableTreeNode).childCount)
        }
    }

    private fun verifyHarbourReview(snapshot: ProjectSnapshot) {
        val target = snapshot.targets.single { it.ref.target == "main" }.ref
        val page =
            interact {
                requests.query<Page<StoryboardView>>(BoardList(target, null), SargaWorkflowServer::storyboards)
            }
        val listed = page.items.single()
        val board = interact { requests.query<StoryboardView>(listed.board, SargaWorkflowServer::storyboard) }
        assertEquals(listed.board, board.board)
        val wanted =
            checkNotNull(board.shots.singleOrNull { it.id == "arrival" }) {
                "Harbour storyboard shots: ${board.shots.map { it.id }}"
            }
        val query = StoryboardActionQuery(board.board, wanted.id)
        val subject = IntellijActionSubject(evidence = IntellijEvidenceSelection(storyboard = query))
        val context = interact(240_000) { requests.actionContext(IntellijActionSelection(subject, snapshot.workspace)) }
        val production =
            checkNotNull(context.actions.singleOrNull { it.id == "storyboard.produce" }) {
                "Harbour shot action IDs: ${context.actions.map { it.id }}"
            }
        val choice =
            checkNotNull(
                production.candidates.singleOrNull { candidate ->
                    val action = candidate.evidence?.storyboardAction
                    candidate.diagnostic == null && action?.id == "harbour-arrival" && action.profile == "installed"
                },
            ) {
                "Harbour shot production: ${production.diagnostic}; ${production.candidates}"
            }
        val selected = checkNotNull(choice.evidence?.storyboardAction)
        assertEquals(wanted.id, selected.shotId)
        assertEquals(":harbour-page", selected.producingTarget)
        val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        val anchor = IntellijActionAnchor(null, null, snapshot.workspace)
        var asked = false
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(
                    message.lines().containsAll(
                        listOf(wanted.title, board.revision, selected.revision, selected.profile),
                    ),
                )
                for (id in selected.review?.entryIds.orEmpty()) assertTrue(message.contains("Entry · $id"))
                asked = true
                Messages.NO
            }
        try {
            interact(240_000) {
                SargaWorkflowAction.dispatchContextual(project, anchor, "storyboard.produce", context.scope, choice)
            }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        assertTrue(asked)
        val after = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        assertEquals(before, after)
    }

    private suspend fun currentThumbnail(window: ToolWindow): ImageIcon? =
        withContext(Dispatchers.EDT) {
            val component = checkNotNull(window.contentManager.selectedContent).component
            UIUtil.findComponentOfType(component, JBLabel::class.java)?.icon as? ImageIcon
        }

    private fun details(window: ToolWindow): JBTextArea {
        val component = checkNotNull(window.contentManager.selectedContent).component
        return checkNotNull(UIUtil.findComponentOfType(component, JBTextArea::class.java))
    }

    private fun tree(window: ToolWindow): Tree {
        val component = checkNotNull(window.contentManager.selectedContent).component
        return checkNotNull(UIUtil.findComponentOfType(component, Tree::class.java))
    }

    private fun selectedItem(tree: Tree): IntellijStoryboardItem =
        (tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject as IntellijStoryboardItem

    private fun selectTreeItem(
        tree: Tree,
        label: String,
    ): DefaultMutableTreeNode {
        val root = tree.model.root as DefaultMutableTreeNode
        val selected =
            root
                .depthFirstEnumeration()
                .asSequence()
                .filterIsInstance<DefaultMutableTreeNode>()
                .single { it.userObject.toString() == label }
        tree.selectionPath = TreePath(selected.path)
        return selected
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
