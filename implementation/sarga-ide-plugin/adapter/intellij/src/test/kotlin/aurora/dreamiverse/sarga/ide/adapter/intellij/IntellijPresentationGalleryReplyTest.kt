package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPreviewLink
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Component
import java.awt.Container
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijPresentationGalleryReplyTest : IntellijNativeReplyTestCase() {
    private val workspace get() = WorkspaceRef("lotus-editorial", Path.of(checkNotNull(project.basePath)).toUri(), 9)
    private val session get() = PresentationSessionRef(workspace, "presentation-1", "a".repeat(64), "host-9")
    private val exact get() =
        PresentationBoardRef(
            session,
            "lotus/film/sequence/arrival",
            "gallery-r9",
            "b".repeat(64),
            "c".repeat(64),
        )
    private val timing get() = PresentationTimingSelection(exact, "d".repeat(64))
    private val cover = URI("http://127.0.0.1:49162/media/arrival-cover")
    private val playUri = URI("http://127.0.0.1:49162/playback/arrival-8")
    private val clock = StoryboardClock(24, 0)
    private val range = StoryboardTickRange(8, 24)
    private val timelineDigest = "e".repeat(64)
    private val gallery get() = IntellijPresentationGallery(project)
    private val board get(): StoryboardView {
        val content = ArtefactRef(cover, "png", "arrival-cover", null, null, null)
        return StoryboardView(
            ArtefactRef(
                workspace.root.resolve("storyboards/arrival.json"),
                "storyboard",
                checkNotNull(exact.sourceDigest),
                null,
                null,
                null,
            ),
            "Arrival",
            checkNotNull(exact.boardRevision),
            listOf(
                StoryboardShot(
                    "street",
                    "Market Street",
                    0,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    listOf(content),
                    null,
                ),
            ),
            emptyList(),
            thumbnail = content,
            presentationBoard = exact,
            presentationTiming = timing,
        )
    }

    fun testScopedGallerySelectsAnAuthoredBoardAndOpensItsExactPanel() =
        withEvidenceWindow { window ->
            val other =
                board.copy(
                    title = "Departure",
                    board = board.board.copy(uri = workspace.root.resolve("storyboards/departure.json")),
                    presentationTiming = null,
                    presentationBoard = exact.copy(boardId = "lotus/film/sequence/departure"),
                )
            page(listOf(board), next = "more")
            page(listOf(other), cursor = "more")
            interact { gallery.gallery(workspace) }
            val catalogue = editorContent("Sarga Storyboards")
            val boardTree = checkNotNull(UIUtil.findComponentOfType(catalogue, Tree::class.java))
            val outline = boardTree.model.root as DefaultMutableTreeNode
            assertEquals(listOf("Arrival", "Departure"), childLabels(outline))
            boardTree.selectionPath = TreePath((outline.getChildAt(0) as DefaultMutableTreeNode).path)
            val first = board.shots.single()
            boardReply(
                board.copy(
                    presentationTiming = null,
                    shots = listOf(first, first.copy(id = "gate", title = "City Gate")),
                ),
            )
            find<JButton>(catalogue).single { it.text == "Open Storyboard" }.doClick()
            awaitCondition { editorContentOrNull("Arrival") != null }
            val player = editorContent("Arrival")
            assertTrue(find<JBLabel>(player).any { it.text == "1 / 2" })
            find<JButton>(player).single { it.accessibleContext.accessibleName == "Next panel" }.doClick()
            assertTrue(find<JBLabel>(player).any { it.text == "2 / 2" })
            assertTrue(find<JBLabel>(player).any { it.text == "City Gate" })

            page(listOf(board, other))
            boardReply()
            interact { gallery.gallery(workspace, source = board.board.uri) }
            assertEquals(listOf("Market Street"), childLabels(outline(window)))
            page(listOf(board))
            interact { gallery.gallery(workspace, source = other.board.uri) }
            assertTrue(evidenceText(window, "Sarga Storyboards").contains("No storyboards match"))
        }

    fun testScopedGalleryRejectsChangedPagesForeignBoardsAndStaleHosts() {
        page(listOf(board), next = "more")
        page(emptyList(), cursor = "more", revision = "gallery-r10")
        assertFailure("catalogue changed") { gallery.catalogue(workspace) }

        page(emptyList(), next = "more")
        page(emptyList(), cursor = "more", next = "more")
        assertFailure("repeated a catalogue page") { gallery.catalogue(workspace) }

        page(listOf(board, board))
        assertFailure("inconsistent storyboard identity") { gallery.catalogue(workspace) }

        val other = exact.copy(session = session.copy(workspace = workspace.copy(revision = 8)))
        page(listOf(board.copy(presentationTiming = null, presentationBoard = other)))
        assertFailure("inconsistent storyboard identity") { gallery.catalogue(workspace) }

        boardReply(
            board.copy(
                presentationTiming = null,
                presentationBoard = exact.copy(session = session.copy(hostGeneration = "closed")),
            ),
        )
        assertFailure("different storyboard selection") { gallery.open(exact) }
    }

    fun testClosesPlaybackWithItsCurrentRevisionAndRetriesOneConcurrentChange() =
        withEvidenceWindow { window ->
            val position =
                PresentationPlaybackSnapshot(
                    PresentationPlaybackRef(exact, timelineDigest, "arrival-playback"),
                    "playing-1",
                    PresentationPlaybackState.PLAYING,
                    clock,
                    range,
                    8,
                    null,
                    0,
                    emptyList(),
                )
            for (closeResult in listOf("success", "stale", "stale-twice", "expired")) {
                boardReply()
                interact { gallery.open(exact) }
                chooseOutline(window, "Arrival")
                viewReply(play = true, view = PresentationViewRef(playUri, exact, position))
                button(window, "Play Storyboard").doClick()
                awaitCondition { find<JButton>(content(window)).any { it.text == "Open Presentation in Browser" } }
                val closed = AtomicBoolean()
                playbackReply(position.copy(stateRevision = "playing-2"), "snapshot")
                when (closeResult) {
                    "success" -> {
                        playbackReply(
                            position.copy(state = PresentationPlaybackState.CLOSED),
                            "close",
                            "playing-2",
                        ) { closed.set(true) }
                    }

                    "stale" -> {
                        playbackReject(position.ref, "playing-2", "PLAYBACK_STATE_STALE")
                        playbackReply(position.copy(stateRevision = "playing-3"), "snapshot")
                        playbackReply(
                            position.copy(state = PresentationPlaybackState.CLOSED),
                            "close",
                            "playing-3",
                        ) { closed.set(true) }
                    }

                    "stale-twice" -> {
                        playbackReject(position.ref, "playing-2", "PLAYBACK_STATE_STALE")
                        playbackReply(position.copy(stateRevision = "playing-3"), "snapshot")
                        playbackReject(position.ref, "playing-3", "PLAYBACK_STATE_STALE") { closed.set(true) }
                    }

                    else -> {
                        playbackReject(position.ref, "playing-2", "PRESENTATION_LEASE_EXPIRED") { closed.set(true) }
                    }
                }
                val active = checkNotNull(window.contentManager.selectedContent)
                assertTrue(window.contentManager.removeContent(active, true))
                awaitCondition { closed.get() }
            }
        }

    fun testAnimaticExportIsScopedAndUsesOnlyTheReviewedReceiptOwner() =
        withEvidenceWindow { window ->
            val planned = exportPlan()
            page(listOf(board))
            select("Choose a storyboard to export", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
            interact { gallery.gallery(workspace, run = true) }

            page(listOf(board))
            boardReply()
            timelineReply()
            select("Choose a storyboard to export") { it.single() }
            select("Animatic format", DialogWrapper.CANCEL_EXIT_CODE) { it.single { name -> "MP4" in name } }
            interact { gallery.gallery(workspace, run = true) }

            page(listOf(board))
            boardReply()
            timelineReply()
            planReply(planned)
            select("Choose a storyboard to export") { it.single() }
            select("Animatic format") { it.single { name -> "WEBM" in name } }
            withReview({ message ->
                assertTrue(message.contains("Replace output"))
                assertTrue(message.contains("Ticks 8–24"))
                Messages.NO
            }) { interact { gallery.gallery(workspace, run = true) } }

            val receipt =
                PresentationReceiptRef(
                    StoryboardReceiptOwner.PRESENTATION,
                    workspace.root,
                    "arrival-animatic",
                    "f".repeat(64),
                )
            for (owner in listOf(StoryboardReceiptOwner.SDK, StoryboardReceiptOwner.PRESENTATION)) {
                page(listOf(board))
                boardReply()
                timelineReply()
                planReply(planned)
                select("Choose a storyboard to export") { it.single() }
                select("Animatic format") { it.single { name -> "WEBM" in name } }
                nativeReply("presentationExport", receipt.copy(ownerKind = owner)) { payload ->
                    val approval = decode<WorkflowInput<PresentationExportReview>>(payload).input
                    assertEquals(planned, approval.plan)
                    assertEquals("export-animatic", approval.grant.action)
                    assertEquals(planned.planRevision, approval.grant.selectionFingerprint)
                    assertEquals(workspace, approval.grant.workspace)
                }
                if (owner == StoryboardReceiptOwner.PRESENTATION) {
                    receiptReply(receipt, PresentationReceiptView(receipt, playUri, "current"))
                    withReview({ Messages.YES }) { interact { gallery.gallery(workspace, run = true) } }
                    assertEquals("Sarga animatic", window.contentManager.selectedContent?.displayName)
                } else {
                    withReview(
                        { Messages.YES },
                    ) { assertFailure("different issuer") { gallery.gallery(workspace, run = true) } }
                }
            }
        }

    fun testPresentationEntryOffersItsOwnPlaybackEvenWithoutAStandalonePanelImage() =
        withEvidenceWindow { window ->
            val current = board.copy(shots = board.shots.map { it.copy(media = emptyList()) })
            boardReply(current)
            interact { gallery.open(exact) }
            chooseOutline(window, "Market Street")
            assertEquals(listOf("Play from Entry"), actionLabels(window))

            viewReply(entry = "street", play = true, view = PresentationViewRef(playUri, exact))
            button(window, "Play from Entry").doClick()
            awaitCondition { find<JButton>(content(window)).any { it.text == "Open Presentation in Browser" } }
            assertEquals("Arrival", window.contentManager.selectedContent?.displayName)
        }

    fun testReopensTheExactSavedPresentationReceiptFromTheAuthoredEntry() =
        withEvidenceWindow { window ->
            val receipt =
                PresentationReceiptRef(
                    StoryboardReceiptOwner.PRESENTATION,
                    workspace.root,
                    "arrival-saved",
                    "f".repeat(64),
                )
            boardReply(board.copy(presentationPreviews = listOf(PresentationPreviewLink(receipt, exact, "street"))))
            interact { gallery.open(exact) }
            chooseOutline(window, "Saved output · street")
            receiptReply(receipt, PresentationReceiptView(receipt, playUri, "current"))
            button(window, "Open Saved Output").doClick()
            awaitTitle(window, "Sarga animatic")
            assertEquals("Open Presentation in Browser", button(window, "Open Presentation in Browser").text)
        }

    fun testCoverOnlyBoardShowsItsReadOnlyActionsAndDoesNotOfferPlayback() =
        withEvidenceWindow { window ->
            val still = board.copy(shots = board.shots.map { it.copy(media = emptyList()) }, presentationTiming = null)
            boardReply(still)
            interact { gallery.open(exact) }
            chooseOutline(window, "Arrival")
            assertEquals(listOf("Open Cover"), actionLabels(window))
            viewReply(view = PresentationViewRef(cover, exact))
            button(window, "Open Cover").doClick()
            awaitCondition { find<JButton>(content(window)).any { it.text == "Open Presentation in Browser" } }
            val shown = checkNotNull(window.contentManager.selectedContent)
            assertTrue(window.contentManager.removeContent(shown, true))
        }

    fun testUntimedBoardWithNoPublishedCoverStillShowsItsAuthoredShot() =
        withEvidenceWindow { window ->
            val shot = board.shots.single().copy(media = emptyList())
            boardReply(board.copy(shots = listOf(shot), thumbnail = null, presentationTiming = null))
            interact { gallery.open(exact) }
            assertEquals("Arrival", window.contentManager.selectedContent?.displayName)
            assertEquals(listOf(shot.title), childLabels(outline(window)))
            chooseOutline(window, "Arrival")
            assertEmpty(actionLabels(window))
            chooseOutline(window, shot.title)
            assertEmpty(actionLabels(window))
        }

    fun testSdkReceiptResolvesTheExactActiveTargetWithoutASecondEditorialSelection() =
        withEvidenceWindow { window ->
            val target = TargetRef(workspace, ":course", "arrival", "sdk", "arrival-graph", SourceDialect.KOTLIN)
            val snapshot =
                ProjectSnapshot(
                    workspace,
                    target.dialect,
                    listOf(
                        TargetModel(
                            target,
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            CapabilitySet(emptySet(), emptyMap(), "targets-r9"),
                        ),
                    ),
                    target,
                    emptyList(),
                )
            val ref =
                PresentationReceiptRef(StoryboardReceiptOwner.SDK, workspace.root, "arrival-frame-8", "f".repeat(64))
            val saved =
                ArtefactRef(
                    workspace.root.resolve("build/street.png"),
                    "png",
                    ref.digest,
                    target,
                    null,
                    null,
                    ref.receiptId,
                )
            boardReply(board.copy(presentationPreviews = listOf(PresentationPreviewLink(ref, exact, null))))
            interact { gallery.open(exact) }
            chooseOutline(window, "Saved output")
            nativeRead("openProject", snapshot) { assertEquals(OpenProject(workspace.root), decode<OpenProject>(it)) }
            nativeReply("storyboardReceipt", mapOf("artefact" to saved)) {
                assertEquals(StoryboardReceiptQuery(workspace, ref, target), decode<StoryboardReceiptQuery>(it))
            }
            nativeReply(
                "artefact",
                ArtefactView(saved, mapOf("frame" to "8"), emptyList(), emptyList(), null, false, emptyList()),
            ) {
                assertEquals(saved, decode<ArtefactRef>(it))
            }
            button(window, "Open Saved Output").doClick()
            awaitTitle(window, "Sarga storyboard output")
            val facts = evidenceText(window, "Sarga storyboard output")
            assertTrue(facts.contains("Receipt · arrival-frame-8"))
            assertTrue(facts.contains("frame  8"))
        }

    fun testAuthoredStoryboardFindsTheIndependentPublishingRootFromItsDeclaration() =
        withEvidenceWindow { window ->
            val root = Files.createTempDirectory("sarga-editorial-board-").toRealPath()
            try {
                Files.createDirectories(root.resolve("gradle"))
                Files.writeString(
                    root.resolve("gradle/presentation.lock.json"),
                    """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation","version":"0.1.0","manifestSha256":"${session.manifestDigest}"}""",
                )
                val authored = Files.createDirectories(root.resolve("storyboards")).resolve("arrival.json")
                Files.writeString(authored, """{"title":"Arrival"}""")
                val file = checkNotNull(VfsUtil.findFile(authored, true))
                val selected = workspace.copy(root = root.toUri())
                val editorial = exact.copy(session = session.copy(workspace = selected))
                val expected =
                    board.copy(
                        board = board.board.copy(uri = authored.toUri()),
                        presentationBoard = editorial,
                        presentationTiming = timing.copy(board = editorial),
                    )
                val context =
                    SimpleDataContext
                        .builder()
                        .add(CommonDataKeys.PROJECT, project)
                        .add(CommonDataKeys.VIRTUAL_FILE, file)
                        .build()
                val event = AnActionEvent.createFromDataContext(ActionPlaces.PROJECT_VIEW_POPUP, null, context)
                val unbound =
                    AnActionEvent.createFromDataContext(
                        ActionPlaces.PROJECT_VIEW_POPUP,
                        null,
                        DataContext.EMPTY_CONTEXT,
                    )
                val menu = SargaContextMenu()
                val scope = IntellijActionScope(null, authored.toUri(), null, null, null)
                nativeReply("actionContext", IntellijActionContext(scope, emptyList())) {
                    assertEquals(
                        IntellijActionSelection(IntellijActionSubject(resource = authored.toUri()), null),
                        decode<IntellijActionSelection>(it),
                    )
                }
                awaitCondition {
                    menu.getChildren(event).none {
                        it.templatePresentation.text ==
                            "Checking Sarga actions…"
                    }
                }
                val open = menu.getChildren(event).single { it.templatePresentation.text == "Open This Storyboard" }
                open.actionPerformed(unbound)
                assertNull(window.contentManager.selectedContent)

                val presentation = PresentationWorkspaceSnapshot(selected, null, null, null, emptyList())
                nativeReply("openPresentationProject", presentation) {
                    assertEquals(OpenProject(selected.root), decode<OpenProject>(it))
                }
                nativeReply(
                    "projectStoryboards",
                    IntellijProjectViewPage(listOf(expected), null, "gallery-r9", emptyList()),
                ) { assertEquals(IntellijProjectViewQuery(selected), decode<IntellijProjectViewQuery>(it)) }
                nativeReply("presentationBoard", expected) { assertEquals(editorial, decode<PresentationBoardRef>(it)) }
                open.actionPerformed(event)
                awaitTitle(window, "Arrival")
                assertEquals(listOf("Market Street"), childLabels(outline(window)))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

    fun testAbsentPresentationCanFallBackButAnInvalidPinRemainsVisible() {
        nativeReject("openPresentationProject", diagnostic("PRESENTATION_PROJECT_UNAVAILABLE"))
        assertNull(interact { gallery.workspace(null) })
        nativeReject("openPresentationProject", diagnostic("PRESENTATION_PIN_NOT_INSTALLED"))
        assertFailure("PRESENTATION_PIN_NOT_INSTALLED") { gallery.workspace(null) }
        val snapshot = PresentationWorkspaceSnapshot(workspace, null, null, null, emptyList())
        nativeReply(
            "openPresentationProject",
            snapshot,
        ) { assertEquals(OpenProject(workspace.root), decode<OpenProject>(it)) }
        assertEquals(snapshot, interact { gallery.workspace(null) })
    }

    fun testAuthoredCatalogueAloneSelectsTheIndependentWorkspaceFromAFileOrDirectory() {
        val root = Files.createTempDirectory("sarga-editorial-catalogue-").toRealPath()
        try {
            val library = Files.createDirectories(root.resolve("src/main/storyboards")).resolve("library.yaml")
            val content = "schemaVersion: 2\nlibrary: {id: arrival, title: Arrival}\nboards: []\n"
            Files.writeString(library, content)
            for (resource in listOf(library, library.parent)) {
                val file = checkNotNull(VfsUtil.findFile(resource, true))
                val snapshot = checkNotNull(interact { gallery.workspace(file) })
                assertEquals(root.toUri(), snapshot.workspace.root)
                assertEquals(library.toUri(), snapshot.catalogue)
                assertEquals(runSourceDigest(content), snapshot.catalogueDigest)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    fun testLookupPrefersTheImportedWorkspaceOverAnUnrelatedProjectRoot() {
        val root = Files.createTempDirectory("sarga-editorial-owner-").toRealPath()
        val adapter = project.service<IntellijAdapter>()
        val selected = workspace.copy(root = root.toUri())
        try {
            val authored = Files.writeString(root.resolve("arrival.yaml"), "title: Arrival\n")
            val file = checkNotNull(VfsUtil.findFile(authored, true))
            val sdk = ProjectSnapshot(selected, SourceDialect.JAVA, emptyList(), null, emptyList())
            val presentation = PresentationWorkspaceSnapshot(selected, null, null, null, emptyList())

            adapter.projectChanged(ProjectChange(selected.root, sdk, false))
            UIUtil.dispatchAllInvocationEvents()
            nativeReject("openPresentationProject", diagnostic("PRESENTATION_PROJECT_UNAVAILABLE")) {
                assertEquals(OpenProject(selected.root), decode<OpenProject>(it))
            }
            assertNull(interact { gallery.workspace(file) })

            adapter.projectChanged(ProjectChange(selected.root, null, false, presentation))
            UIUtil.dispatchAllInvocationEvents()
            nativeReply("openPresentationProject", presentation) {
                assertEquals(OpenProject(selected.root), decode<OpenProject>(it))
            }
            assertEquals(presentation, interact { gallery.workspace(file) })
        } finally {
            adapter.projectChanged(ProjectChange(selected.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            root.toFile().deleteRecursively()
        }
    }

    fun testAuthoredLocatorKeepsBothBoardsWhenTheSourceDeclaresMoreThanOne() =
        withEvidenceWindow { window ->
            val second = exact.copy(boardId = "lotus/film/sequence/departure")
            val departure = board.copy(title = "Departure", presentationBoard = second, presentationTiming = null)
            page(listOf(board, departure))

            interact { gallery.gallery(workspace, source = board.board.uri) }

            assertEquals("Sarga Storyboards", window.contentManager.selectedContent?.displayName)
            assertEquals(listOf("Arrival", "Departure"), childLabels(outline(window)))
            chooseOutline(window, "Departure")
            nativeReply("presentationBoard", departure) { assertEquals(second, decode<PresentationBoardRef>(it)) }
            button(window, "Open Storyboard").doClick()
            awaitTitle(window, "Departure")
        }

    fun testGalleryRejectsAnSdkBoardWithoutAPresentationIdentity() {
        page(listOf(board.copy(presentationBoard = null, presentationTiming = null)))
        assertFailure("Required value was null") { gallery.catalogue(workspace) }
    }

    fun testBoardOpenRejectsAnUnboundOrSubstitutedStoryboardWithoutChangingTheOutline() =
        withEvidenceWindow {
            page(listOf(board))
            interact { gallery.gallery(workspace) }
            val previous = editorContent("Sarga Storyboards")
            val departure = exact.copy(boardId = "lotus/film/sequence/departure")
            for ((identity, diagnostic) in listOf(
                null to "Required value was null",
                departure to "different storyboard selection",
            )) {
                boardReply(board.copy(presentationBoard = identity, presentationTiming = null))
                assertFailure(diagnostic) { gallery.open(exact) }
                assertSame(previous, editorContent("Sarga Storyboards"))
                val outline =
                    checkNotNull(
                        UIUtil.findComponentOfType(previous, Tree::class.java),
                    ).model.root as DefaultMutableTreeNode
                assertEquals(listOf("Arrival"), childLabels(outline))
            }
        }

    fun testGalleryOpensTheExactEntrySelectedByTheContextMenu() =
        withEvidenceWindow { window ->
            val entry = exact.copy(entryId = "street")
            val reply = board.copy(presentationBoard = entry, presentationTiming = null)
            val editorial = mapOf("presentationBoard" to entry)
            val candidate =
                decode<IntellijActionCandidate>(
                    wireJson.toJsonTree(mapOf("label" to "Open This Storyboard", "workflow" to editorial)),
                )
            val scope = IntellijActionScope(workspace, board.board.uri, null, null, null)
            nativeReply("presentationBoard", reply) { assertEquals(entry, decode<PresentationBoardRef>(it)) }

            interact { project.service<IntellijStoryboards>().contextual("storyboard.open-board", scope, candidate) }

            assertEquals("Arrival", window.contentManager.selectedContent?.displayName)
            assertEquals("Market Street", (tree(window).lastSelectedPathComponent as DefaultMutableTreeNode).toString())
        }

    fun testProjectStoryboardActionUsesPresentationWithoutRequestingAnSdkTarget() =
        withEvidenceWindow {
            val editor = project.service<IntellijCreativeViews>()
            val scoped =
                PresentationWorkspaceSnapshot(workspace, board.board.uri, exact.sourceDigest, null, emptyList())
            for (run in listOf(false, true)) {
                nativeReply(
                    "openPresentationProject",
                    scoped,
                ) { assertEquals(OpenProject(workspace.root), decode<OpenProject>(it)) }
                page(listOf(board))
                if (run) select("Choose a storyboard to export", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
                interact { editor.storyboard(null, run) }

                assertGalleryBoard("Arrival")
            }
        }

    fun testContextualPresentationGalleryUsesItsOwnWorkspaceInsteadOfTheFallbackProject() =
        withEvidenceWindow {
            val editorial = mapOf("presentationWorkspace" to workspace)
            val candidate =
                decode<IntellijActionCandidate>(
                    wireJson.toJsonTree(mapOf("label" to "View Storyboards", "workflow" to editorial)),
                )
            val scope = IntellijActionScope(workspace.copy(revision = 8), workspace.root, null, null, null)
            page(listOf(board))

            interact { project.service<IntellijStoryboards>().contextual("storyboard.gallery", scope, candidate) }

            assertGalleryBoard("Arrival")
        }

    fun testExportRejectsAnUntimedBoardBeforeRequestingAnExportPlan() {
        page(listOf(board))
        boardReply(board.copy(presentationTiming = null))
        select("Choose a storyboard to export") { it.single() }
        assertFailure("no timed animatic export") { gallery.gallery(workspace, run = true) }
    }

    fun testExportKeepsTheBoardViewWhenTheReceiptReportsStaleOutput() =
        withEvidenceWindow { window ->
            boardReply()
            interact { gallery.open(exact) }
            val source = checkNotNull(window.contentManager.selectedContent)
            val plan = exportPlan().copy(previousOutputDigest = null)
            val receipt =
                PresentationReceiptRef(
                    StoryboardReceiptOwner.PRESENTATION,
                    workspace.root,
                    "arrival-animatic",
                    "f".repeat(64),
                )
            page(listOf(board))
            boardReply()
            timelineReply()
            planReply(plan)
            select("Choose a storyboard to export") { it.single() }
            select("Animatic format") { it.single { name -> "WEBM" in name } }
            nativeReply("presentationExport", receipt) { payload ->
                val approved = decode<WorkflowInput<PresentationExportReview>>(payload).input
                assertEquals(plan, approved.plan)
                assertEquals(plan.planRevision, approved.grant.selectionFingerprint)
            }
            receiptReply(receipt, PresentationReceiptView(receipt, null, "stale"))

            withReview({ note ->
                assertFalse(note.contains("Replace output"))
                Messages.YES
            }) {
                assertFailure("Presentation export is stale") { gallery.gallery(workspace, run = true) }
            }
            assertSame(source, window.contentManager.selectedContent)
        }

    private fun page(
        items: List<StoryboardView>,
        cursor: String? = null,
        next: String? = null,
        revision: String = "gallery-r9",
    ) {
        nativeReply("projectStoryboards", IntellijProjectViewPage(items, next, revision, emptyList())) {
            assertEquals(IntellijProjectViewQuery(workspace, cursor = cursor), decode<IntellijProjectViewQuery>(it))
        }
    }

    private fun boardReply(value: StoryboardView = board) {
        nativeReply("presentationBoard", value) { assertEquals(exact, decode<PresentationBoardRef>(it)) }
    }

    private fun viewReply(
        entry: String? = null,
        play: Boolean = false,
        view: PresentationViewRef,
    ) {
        nativeReply("presentationView", view) {
            val payload = it.asJsonObject
            assertEquals(exact, decode<PresentationBoardRef>(payload.get("board")))
            assertEquals(entry, payload.get("entryId")?.asString)
            assertEquals(play, payload.get("playback").asBoolean)
        }
    }

    private fun playbackReply(
        value: PresentationPlaybackSnapshot,
        kind: String,
        expected: String? = null,
        consumed: () -> Unit = {},
    ) {
        nativeReply("presentationPlayback", value) {
            val payload = it.asJsonObject
            assertEquals(value.ref, decode<PresentationPlaybackRef>(payload.get("ref")))
            assertEquals(kind, payload.get("kind").asString)
            assertEquals(expected, payload.get("expectedStateRevision")?.asString)
            consumed()
        }
    }

    private fun playbackReject(
        ref: PresentationPlaybackRef,
        revision: String,
        code: String,
        consumed: () -> Unit = {},
    ) {
        nativeReject("presentationPlayback", diagnostic(code)) {
            val payload = it.asJsonObject
            assertEquals(ref, decode<PresentationPlaybackRef>(payload.get("ref")))
            assertEquals("close", payload.get("kind").asString)
            assertEquals(revision, payload.get("expectedStateRevision").asString)
            consumed()
        }
    }

    private fun timelineReply() {
        nativeReply(
            "presentationTimeline",
            PresentationTimeline(timing, timelineDigest, clock, range, null, Page(emptyList(), null, "timing")),
        ) {
            assertEquals(PresentationTimelineQuery(timing), decode<PresentationTimelineQuery>(it))
        }
    }

    private fun exportPlan(): PresentationExportPlan {
        val encoding = PresentationExportEncoding("webm", "vp9", 1920, 1080, 24, 1, "opus", 48_000)
        val destination = "build/presentation/animatics/${exact.boardId}.webm"
        val selection = PresentationExportSelection(timing, timelineDigest, range, encoding, destination)
        return PresentationExportPlan(
            selection,
            "arrival-export",
            "approval-r2",
            timelineDigest,
            destination,
            "f".repeat(64),
            clock,
        )
    }

    private fun planReply(plan: PresentationExportPlan) {
        nativeReply("presentationExportPlan", plan) {
            assertEquals(plan.selection, decode<PresentationExportSelection>(it))
        }
    }

    private fun receiptReply(
        receipt: PresentationReceiptRef,
        view: PresentationReceiptView,
    ) {
        nativeReply("storyboardReceipt", mapOf("view" to view)) {
            assertEquals(StoryboardReceiptQuery(workspace, receipt, null), decode<StoryboardReceiptQuery>(it))
        }
    }

    private fun assertFailure(
        expected: String,
        action: suspend () -> Any?,
    ) {
        val error = interact { runCatching { action() }.exceptionOrNull() }
        assertTrue("Expected $expected, got $error", error?.message?.contains(expected) == true)
    }

    private fun actionLabels(window: ToolWindow) =
        find<JButton>(content(window)).map { it.text }.filterNot { it in setOf("Previous", "Next") }

    private fun editorContentOrNull(title: String) =
        FileEditorManager
            .getInstance(project)
            .openFiles
            .filterIsInstance<SargaEditorFile>()
            .singleOrNull { it.name == title }
            ?.view

    private fun editorContent(title: String) = checkNotNull(editorContentOrNull(title))

    private fun assertGalleryBoard(title: String) {
        val tree = checkNotNull(UIUtil.findComponentOfType(editorContent("Sarga Storyboards"), Tree::class.java))
        assertEquals(listOf(title), childLabels(tree.model.root as DefaultMutableTreeNode))
    }

    private fun content(window: ToolWindow) = checkNotNull(window.contentManager.selectedContent).component

    private fun tree(window: ToolWindow) = checkNotNull(UIUtil.findComponentOfType(content(window), Tree::class.java))

    private fun outline(window: ToolWindow) = tree(window).model.root as DefaultMutableTreeNode

    private fun childLabels(node: DefaultMutableTreeNode) = node.children().toList().map(Any::toString)

    private fun chooseOutline(
        window: ToolWindow,
        label: String,
    ) {
        val node =
            outline(window).depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.single {
                it.toString() ==
                    label
            }
        tree(window).selectionPath = TreePath(node.path)
    }

    private fun button(
        window: ToolWindow,
        label: String,
    ): JButton =
        find<JButton>(content(window)).single {
            it.text ==
                label
        }

    private fun awaitTitle(
        window: ToolWindow,
        title: String,
    ) = awaitCondition { window.contentManager.selectedContent?.displayName == title }

    private fun awaitCondition(check: () -> Boolean) {
        interact {
            withTimeout(8_000) {
                while (!withContext(Dispatchers.EDT) { check() }) delay(20)
            }
        }
    }

    private fun diagnostic(code: String) = Diagnostic(code, "error", "Provider reported $code.", null, null, null)

    private inline fun <reified T : Component> find(root: Container): List<T> =
        descendants(root).filterIsInstance<T>().toList()

    private fun descendants(root: Container): Sequence<Component> =
        root.components.asSequence().flatMap {
            if (it is Container) {
                sequenceOf(
                    it,
                ) + descendants(it)
            } else {
                sequenceOf(it)
            }
        }
}
