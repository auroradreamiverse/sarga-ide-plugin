package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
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

    fun testGalleryUsesTheActionTargetWhenNoWorkspaceWasProvidedSeparately() {
        val (snapshot, board) = liveArrival()
        val target = checkNotNull(board.board.target)
        val choice = storyboardChoice(board, withTarget = true)
        val scope = IntellijActionScope(null, null, null, null, null)
        withWindow { window ->
            interact { storyboards.contextual("storyboard.gallery", scope, choice) }
            assertEquals("Sarga Storyboards", window.contentManager.selectedContent?.displayName)
            val root = tree(window).model.root as DefaultMutableTreeNode
            assertEquals(1, root.childCount)
            val selected = selectedItem(tree(window))
            assertTrue(selected.label.contains(target.target))
            assertTrue(details(window).text.contains(snapshot.workspace.root.toASCIIString()))
        }
    }

    fun testGalleryReportsWhenNoProjectIsSelected() {
        val scope = IntellijActionScope(null, null, null, null, null)
        storyboardFailure("Select the storyboard project.") {
            storyboards.contextual("storyboard.gallery", scope, null)
        }
    }

    fun testOpeningAShotRequiresAnExactBoardSelection() {
        val scope = IntellijActionScope(null, null, null, null, null)
        storyboardFailure("Select the exact SDK storyboard or shot.") {
            storyboards.contextual("storyboard.open-shot", scope, null)
        }
    }

    fun testUnavailableStoryboardActionReportsTheSdkDiagnostic() {
        val (_, board) = liveArrival()
        val reason =
            Diagnostic(
                "STORYBOARD_PRODUCTION_STALE",
                "error",
                "Open the current storyboard revision.",
                null,
                null,
                null,
            )
        val candidate = storyboardChoice(board).copy(diagnostic = reason)
        val scope = IntellijActionScope(board.board.target?.workspace, null, null, null, null)
        storyboardFailure(reason.description()) { storyboards.contextual("storyboard.produce", scope, candidate) }
    }

    fun testProductionRequiresTheSdkActionForTheSelectedBoard() {
        val (_, board) = liveArrival()
        val scope = IntellijActionScope(board.board.target?.workspace, null, null, null, null)
        storyboardFailure("Select an exact SDK storyboard action.") {
            storyboards.contextual("storyboard.produce", scope, storyboardChoice(board))
        }
    }

    fun testProductionRejectsAStaleBoardBeforeRequestingApproval() {
        val (_, board) = liveArrival()
        val previous = board.copy(revision = "before-the-last-board-edit")
        storyboardFailure("The selected storyboard changed. Open it again.") {
            storyboards.chooseProduction(previous, null)
        }
    }

    fun testGalleryWithSavedLocalSourceOpensItsExactBoardDirectly() {
        val (snapshot, board) = liveArrival()
        val source = checkNotNull(board.sdkIdentity?.source)
        VfsRootAccess.allowRootAccess(testRootDisposable, Path.of(snapshot.workspace.root).toString())
        val file = checkNotNull(VfsUtil.findFile(Path.of(source), true))
        project.service<IntellijAdapter>().projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
        UIUtil.dispatchAllInvocationEvents()
        withWindow { window ->
            interact { storyboards.authored(file) }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(board.revision))
            assertTrue(details(window).text.contains(source.toASCIIString()))
        }
    }

    fun testUnsavedStoryboardSourceIsRejectedBeforeProjectDiscovery() {
        val directory = Files.createTempDirectory("sarga-intellij-storyboard-source-").toRealPath()
        val source = directory.resolve("Route.sarga")
        val authored = "val arrival = \"Course introduction\"\n"
        Files.writeString(source, authored)
        try {
            val file = checkNotNull(VfsUtil.findFile(source, true))
            val documents = FileDocumentManager.getInstance()
            val document = checkNotNull(documents.getDocument(file))
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// unsaved edit\n") }
            try {
                storyboardFailure("Save the storyboard source before opening its board.") { storyboards.authored(file) }
                assertEquals(authored, Files.readString(source))
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { document.setText(authored) }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun testStoryboardSourceActionOnlyAcceptsAuthoredFilesInTheStoryboardDirectory() {
        val directory = Files.createTempDirectory("sarga-intellij-storyboard-context-").toRealPath()
        try {
            val folder = Files.createDirectories(directory.resolve("Storyboards"))
            val declaration =
                Files.writeString(
                    folder.resolve("Arrival.SARGA"),
                    """val arrival = "Course introduction"""",
                )
            val document = Files.writeString(folder.resolve("Arrival.json"), """{"title":"Arrival"}""")
            val image = Files.writeString(folder.resolve("Cover.txt"), "preview")
            val outside =
                Files.writeString(
                    directory.resolve("Arrival.sarga"),
                    """val arrival = "Course introduction"""",
                )
            val paths = mapOf(declaration to true, document to true, image to false, outside to false, folder to false)
            for ((path, expected) in paths) {
                val file = checkNotNull(VfsUtil.findFile(path, true))
                assertEquals(path.fileName.toString(), expected, IntellijStoryboards.supportsSource(file))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun testOpeningALinkedPanelImageUsesItsExactShotAndLocalMedia() {
        val (_, board) = liveArrival()
        val shot = board.shots.single { it.id == "arrival-pickup" }
        val panel = shot.media.single { it.format == "png" && it.receiptId == null }
        withWindow { window ->
            interact { storyboards.open(board.board, shot.id) }
            val label = Path.of(panel.uri).fileName.toString()
            val outline = tree(window)
            val shotNode = outline.lastSelectedPathComponent as DefaultMutableTreeNode
            assertTrue(shotNode.userObject.toString().contains(shot.id))
            val imageNode =
                shotNode
                    .children()
                    .asSequence()
                    .filterIsInstance<DefaultMutableTreeNode>()
                    .single { it.userObject.toString() == label }
            outline.selectionPath = TreePath(imageNode.path)
            val media = selectedItem(outline)
            assertTrue(media.details.contains(shot.id))
            interact { media.actions.getValue("Open Linked Media")() }
            assertEquals(shot.title, window.contentManager.selectedContent?.displayName)
            val image = checkNotNull(currentThumbnailOnEdt(window))
            assertTrue(image.iconWidth > 0)
            assertTrue(details(window).text.contains(panel.uri.toASCIIString()))
        }
    }

    fun testStoryboardSummaryRetainsTheAuthoredGroupsLibraryAndReadingOrder() {
        val (_, board) = liveArrival()
        val identity = checkNotNull(board.sdkIdentity)
        val summary = storyboardSummary(board)
        assertTrue(summary.contains("Revision  ${board.revision}"))
        assertTrue(summary.contains("Type · ${identity.kind}"))
        assertTrue(summary.contains("Subject · ${identity.subject}"))
        assertTrue(summary.contains("Library · ${identity.library}"))
        assertTrue(summary.contains("Origin · ${identity.sourceKind}"))
        for (group in board.groups) {
            assertTrue(summary.contains("${group.title} · ${group.id} · ${group.entries.joinToString()}"))
            assertTrue(summary.contains(group.description.orEmpty()))
        }
        val locations =
            board.shots.sortedBy { it.position }.map {
                summary.indexOf("${it.title} · ${it.id} · Reading order ${it.position}")
            }
        assertTrue(locations.all { it >= 0 })
        assertEquals(locations.sorted(), locations)
    }

    fun testContextualOpenUsesTheBoardAndKeepsItsWholeBoardActions() {
        val (snapshot, board) = liveArrival()
        val scope = IntellijActionScope(snapshot.workspace, null, null, null, null)
        withWindow { window ->
            interact { storyboards.contextual("storyboard.open", scope, storyboardChoice(board)) }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            val root = tree(window).model.root as DefaultMutableTreeNode
            val selected = selectedItem(tree(window))
            assertSame(root.userObject, selected)
            assertTrue(
                selected.actions.keys.containsAll(listOf("Open Source", "Storyboard Production", "View Results")),
            )
            assertFalse(selected.actions.containsKey("Open Selected Shot"))
            assertTrue(details(window).text.contains(board.revision))
        }
    }

    fun testProjectGalleryFromTheAuthoredFileUsesTheOwningWorkspace() {
        val (snapshot, board) = liveArrival()
        val source = Path.of(checkNotNull(board.sdkIdentity?.source))
        VfsRootAccess.allowRootAccess(testRootDisposable, Path.of(snapshot.workspace.root).toString())
        val file = checkNotNull(VfsUtil.findFile(source, true))
        project.service<IntellijAdapter>().projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
        UIUtil.dispatchAllInvocationEvents()

        withWindow { window ->
            interact { storyboards.gallery(file) }
            val selected = selectedItem(tree(window))
            assertEquals("Sarga Storyboards", window.contentManager.selectedContent?.displayName)
            assertTrue(selected.label.contains(board.title))
            assertTrue(details(window).text.contains(snapshot.workspace.root.toASCIIString()))
        }
    }

    fun testGalleryWithForeignSourceDoesNotSilentlyChooseTheCurrentBoard() {
        val (snapshot, board) = liveArrival()
        val foreign = snapshot.workspace.root.resolve("storyboards/Departure.sarga")
        withWindow { window ->
            interact { storyboards.gallery(snapshot.workspace, source = foreign) }
            assertEquals("Sarga Storyboards", window.contentManager.selectedContent?.displayName)
            val outline = tree(window).model.root as DefaultMutableTreeNode
            assertEquals(0, outline.childCount)
            val summary = details(window).text
            assertFalse(summary.contains(board.revision))
            assertTrue(summary.contains("Sarga reported no storyboards for this selection."))
        }
    }

    fun testShotOutlineOpensOnlyTheSelectedPickupWithItsOwnActions() {
        val (_, board) = liveArrival()
        val pickup = board.shots.single { it.id == "arrival-pickup" }
        withWindow { window ->
            interact { storyboards.open(board.board, expectedRevision = board.revision) }
            val outline = tree(window)
            val shotNode =
                selectTreeItem(outline, listOfNotNull(pickup.title, pickup.id, pickup.panelId).joinToString(" · "))
            val item = shotNode.userObject as IntellijStoryboardItem
            interact { item.actions.getValue("Open Selected Shot")() }

            assertEquals(pickup.title, window.contentManager.selectedContent?.displayName)
            val selected = selectedItem(tree(window))
            assertEquals(item.label, selected.label)
            assertTrue(selected.details.contains("Reading order ${pickup.position}"))
            assertTrue(selected.actions.containsKey("Storyboard Production"))
        }
    }

    fun testBoardSourceActionOpensTheExactPublishedSource() {
        val (snapshot, board) = liveArrival()
        val uri = checkNotNull(board.sdkIdentity?.source)
        val file = checkNotNull(VfsUtil.findFile(Path.of(uri), true))
        VfsRootAccess.allowRootAccess(testRootDisposable, Path.of(snapshot.workspace.root).toString())
        val editors = FileEditorManager.getInstance(project)
        val alreadyOpen = editors.isFileOpen(file)
        withWindow { window ->
            interact { storyboards.open(board.board, expectedRevision = board.revision) }
            val source = selectedItem(tree(window)).actions.getValue("Open Source")
            val previous = Files.readAllBytes(Path.of(uri))
            try {
                interact { source() }
                assertTrue(editors.isFileOpen(file))
                assertTrue(previous.contentEquals(Files.readAllBytes(Path.of(uri))))
            } finally {
                if (!alreadyOpen) editors.closeFile(file)
            }
        }
    }

    fun testWholeBoardWithoutPlaybackDoesNotOfferSavedMediaForAnUnpinnedCover() {
        val (_, board) = liveArrival()
        assertTrue(IntellijStoryboardPlayback.attachments(board, null).isEmpty())
        assertNotNull(board.thumbnail)
        withWindow { window ->
            interact { storyboards.open(board.board) }
            val selected = selectedItem(tree(window))
            assertEquals(board.thumbnail, selected.cover)
            assertFalse(selected.actions.containsKey("Preview Saved Media"))
            assertTrue(selected.actions.containsKey("View Results"))
        }
    }

    fun testPickupWithoutProductionPrerequisiteReportsTheExactSdkReason() {
        val (_, board) = liveArrival()
        val pickup = board.shots.single { it.id == "arrival-pickup" }
        val choices = productionActions(board, pickup.id)
        assertTrue(choices.none { it.prerequisites.isEmpty() })
        val message =
            choices
                .flatMap { it.prerequisites }
                .joinToString("\n") { it.description() }
                .ifBlank { "The installed SDK has no production action for this storyboard selection." }

        val review =
            TestDialogManager.setTestDialog { error("Unavailable production must not request approval.") }
        try {
            storyboardFailure(message) { storyboards.chooseProduction(board, pickup.id) }
        } finally {
            TestDialogManager.setTestDialog(review)
        }
    }

    fun testProductionRejectsADeletedShotBeforeReadingItsActions() {
        val (_, board) = liveArrival()
        storyboardFailure("The selected shot is no longer in this board.") {
            storyboards.chooseProduction(board, "removed-pickup")
        }
    }

    fun testArchivedUnrealProductionReportsTheSdkStageDiagnosticBeforeReview() {
        val (_, board) = liveArrival()
        val shot = board.shots.single { it.id == "arrival" }
        val unexpected = TestDialogManager.setTestDialog { error("A stale stage cannot request production approval.") }
        try {
            storyboardFailure(
                "STORYBOARD_PRODUCTION_STALE: The Unreal stage does not match the reviewed board, scope, or format.",
            ) {
                storyboards.chooseProduction(board, shot.id)
            }
        } finally {
            TestDialogManager.setTestDialog(unexpected)
        }
    }

    fun testPickupResultsDoNotTreatAnUnpublishedImageAsASavedReceipt() {
        val (_, board) = liveArrival()
        val pickup = board.shots.single { it.id == "arrival-pickup" }
        assertTrue(pickup.media.none { it.receiptId != null })
        withWindow { window ->
            interact { storyboards.open(board.board, pickup.id) }
            interact { selectedItem(tree(window)).actions.getValue("View Results")() }
            assertEquals("Storyboard Results", window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains("Entry · ${pickup.id}"))
            assertTrue(details(window).text.contains("Sarga returned no results for this selection."))
        }
    }

    fun testStandaloneStoryboardPickerDeclineLeavesTheExistingStoryboardViewUntouched() =
        withStandaloneArrival { file, board, window ->
            interact { storyboards.open(board.board) }
            val open = window.contentManager.selectedContent
            select("Sarga Storyboard", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it == "${board.title} · ${board.revision}" }
            }
            interact { project.service<IntellijCreativeViews>().storyboard(file, run = false) }
            assertSame(open, window.contentManager.selectedContent)
        }

    fun testStandaloneStoryboardProductionListsTheBoardAndItsExactShotOrderBeforeApproval() =
        withStandaloneArrival { file, board, window ->
            select("Sarga Storyboard") { labels -> labels.single { it == "${board.title} · ${board.revision}" } }
            select("Storyboard Production Scope", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Whole board") + board.shots.map { "${it.title} · ${it.id}" }, labels)
                labels.last()
            }
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    error("A dismissed scope unexpectedly requested approval: $detail")
                }
            try {
                interact { project.service<IntellijCreativeViews>().storyboard(file, run = true) }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(board.revision))
        }

    fun testStandaloneStoryboardPreviewSelectionCanBeDismissedWithoutOpeningAnyShotMedia() =
        withStandaloneArrival { file, board, window ->
            select("Sarga Storyboard") { labels -> labels.single { it == "${board.title} · ${board.revision}" } }
            select("Preview Storyboard", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                val expected =
                    board.shots.map { "${it.title} · ${it.id}" } +
                        listOfNotNull("Whole-board outputs".takeIf { board.outputs.isNotEmpty() })
                assertEquals(expected, labels)
                labels.first()
            }
            interact { project.service<IntellijCreativeViews>().storyboard(file, run = false) }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(board.revision))
        }

    fun testStandaloneStoryboardCanReadTheExactSavedPickupPanel() =
        withStandaloneArrival { file, board, window ->
            val shot = board.shots.single { it.id == "arrival-pickup" }
            val image = shot.media.single { it.format in setOf("png", "image/png") }
            select("Sarga Storyboard") { labels -> labels.single { it == "${board.title} · ${board.revision}" } }
            select("Preview Storyboard") { labels ->
                assertTrue(labels.contains("Arrival · arrival"))
                labels.single { it == "${shot.title} · ${shot.id}" }
            }
            if (shot.media.size > 1) {
                select("Shot Media") { labels -> labels.single { it.contains(image.uri.toString()) } }
            }
            interact { project.service<IntellijCreativeViews>().storyboard(file, run = false) }
            assertEquals(shot.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(image.uri.toString()))
        }

    fun testStandaloneProductionRoutesTheChosenShotThroughTheSdkPrerequisite() =
        withStandaloneArrival { file, board, window ->
            val shot = board.shots.single { it.id == "arrival" }
            select("Sarga Storyboard") { it.single { choice -> choice == "${board.title} · ${board.revision}" } }
            select("Storyboard Production Scope") { it.single { choice -> choice == "${shot.title} · ${shot.id}" } }
            val previous = TestDialogManager.setTestDialog { error("Unavailable production requested approval: $it") }
            try {
                storyboardFailure(
                    "STORYBOARD_PRODUCTION_STALE: The Unreal stage does not match the reviewed board, scope, or format.",
                ) {
                    project.service<IntellijCreativeViews>().storyboard(file, run = true)
                }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains(board.revision))
        }

    fun testUnresolvedStoryboardOmitsTheTimelineButKeepsTheExactShot() {
        val (_, board) = liveArrival()
        val shot = board.shots.single { it.id == "arrival" }
        assertNull(board.timing)
        withWindow { window ->
            interact { storyboards.open(board.board, shot.id, board.revision) }
            val outline = selectedItem(tree(window))
            assertTrue(outline.label.contains(shot.id))
            assertFalse("View Timeline" in outline.actions)
            assertTrue("Open Selected Shot" in outline.actions)
            assertTrue("View Results" in outline.actions)
            assertEquals(shot.title, window.contentManager.selectedContent?.displayName)
            assertTrue(details(window).text.contains("Reading order ${shot.position}"))
        }
    }

    private fun withStandaloneArrival(use: (VirtualFile, StoryboardView, ToolWindow) -> Unit) {
        val (snapshot, board) = liveArrival()
        val target = checkNotNull(board.board.target)
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val file = checkNotNull(VfsUtil.findFile(Path.of(snapshot.workspace.root), true))
        withWindow { window -> use(file, board, window) }
    }

    private fun productionActions(
        board: StoryboardView,
        shot: String?,
    ): List<StoryboardAction> =
        interact { requests.query(StoryboardActionQuery(board.board, shot), SargaWorkflowServer::storyboardActions) }

    private val storyboards get() = project.service<IntellijStoryboards>()

    private fun liveArrival(): Pair<ProjectSnapshot, StoryboardView> {
        val evidence = environmentPath("SARGA_INTELLIJ_STORYBOARD_EVIDENCE")
        val archived = readEvidence<ProjectSnapshot>(evidence.resolve("arrival-project.json"))
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val ref =
            interact { requests.projectStoryboards(IntellijProjectViewQuery(snapshot.workspace)) }
                .items
                .single { it.title == "Arrival" }
                .board
        return snapshot to interact { requests.query<StoryboardView>(ref, SargaWorkflowServer::storyboard) }
    }

    private fun currentThumbnailOnEdt(window: ToolWindow): ImageIcon? = interact { currentThumbnail(window) }

    private fun storyboardFailure(
        message: String,
        execute: suspend () -> Unit,
    ) {
        val failure = interact { runCatching { execute() }.exceptionOrNull() }
        assertEquals(message, failure?.message)
    }

    private fun storyboardChoice(
        board: StoryboardView,
        withTarget: Boolean = false,
    ): IntellijActionCandidate =
        IntellijActionCandidate(
            board.title,
            board.board.target.takeIf { withTarget },
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            IntellijEvidenceChoice(board.board, null, null, null, null, null, null, null, null, null),
            null,
            null,
        )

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
