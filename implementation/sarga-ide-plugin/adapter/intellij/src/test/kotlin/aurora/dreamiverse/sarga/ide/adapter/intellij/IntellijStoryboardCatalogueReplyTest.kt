package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardGroup
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.net.URI
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijStoryboardCatalogueReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijStoryboards>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val authored = workspace.root.resolve("storyboards/Arrival.sarga")
    private val span = SourceSpan(authored, 1, Range(0, 72), "sha256-authored-arrival")
    private val ref = ArtefactRef(authored, "storyboard-source", "board-identity", target, null, span)
    private val first =
        StoryboardShot("entry", "Enter the courtyard", 0, null, null, emptyList(), emptyList(), emptyList(), span)
    private val last = first.copy(id = "exit", title = "Leave the courtyard", source = null, position = 1)
    private val identity =
        StoryboardIdentity("arrival", "typed", "course", "campaign", "source", authored, span.contentDigest, null, null)
    private val board =
        StoryboardView(ref, "Arrival", "arrival-r9", listOf(first, last), emptyList(), sdkIdentity = identity)
    private val unavailable = Diagnostic("BOARD_UNAVAILABLE", "error", "Publish the typed board.", null, null, null)

    fun testOneMatchingAuthoredBoardReopensTheExactExpectedRevision() =
        withEvidenceWindow { window ->
            val old =
                board.copy(
                    board = ref.copy(identity = "old-identity"),
                    revision = "arrival-r8",
                    sdkIdentity = identity.copy(sourceDigest = "old-source"),
                )
            val elsewhere =
                board.copy(
                    board = ref.copy(uri = authored.resolve("Departure.sarga")),
                    sdkIdentity = identity.copy(source = authored.resolve("Departure.sarga")),
                )
            gallery(listOf(old, elsewhere, board, board))
            opened(board)
            interact { controls.gallery(workspace, source = authored, sourceDigest = span.contentDigest) }
            assertEquals("Arrival", window.title())
            assertEquals("Arrival", item(window).label)
        }

    fun testMissingOrLegacyDigestDoesNotExcludeTheExactReportedSource() =
        withEvidenceWindow { window ->
            val unpinnedSpan = span.copy(contentDigest = null)
            val olderSdk = board.copy(board = ref.copy(source = unpinnedSpan), sdkIdentity = null)
            for ((entry, digest) in listOf(
                olderSdk to span.contentDigest,
                board.copy(sdkIdentity = null) to null,
                board.copy(sdkIdentity = identity.copy(sourceDigest = null), board = ref.copy(source = unpinnedSpan)) to
                    span.contentDigest,
            )) {
                gallery(listOf(entry))
                opened(entry)
                interact { controls.gallery(workspace, source = authored, sourceDigest = digest) }
                assertEquals(entry.title, window.title())
            }
        }

    fun testGalleryWithTwoBoardsFromTheSameSourceKeepsBothOwnersVisible() =
        withEvidenceWindow { window ->
            val alternate =
                board.copy(
                    board = ref.copy(identity = "alternate-board", target = target.copy(module = ":alternate")),
                    title = "Arrival Alternate",
                    sdkIdentity = identity.copy(id = "alternate"),
                )
            gallery(
                listOf(board, alternate),
                issues = listOf(IntellijProjectTargetDiagnostic(target, listOf(unavailable, unavailable))),
            )
            interact { controls.gallery(workspace, source = authored, sourceDigest = span.contentDigest) }
            assertEquals("Sarga Storyboards", window.title())
            val root = tree(window).model.root as DefaultMutableTreeNode
            val outline = root.userObject as IntellijStoryboardItem
            assertEquals(
                listOf("Arrival · :course · course · typed", "Arrival Alternate · :alternate · course · typed"),
                outline.children.map { it.label },
            )
            assertEquals(1, Regex(unavailable.code).findAll(outline.details).count())
        }

    fun testUnmatchedSourceShowsTheCatalogueDiagnosticWithoutReopeningAnyBoard() =
        withEvidenceWindow { window ->
            val cases =
                listOf(
                    authored.resolve("Different.sarga") to span.contentDigest,
                    authored to "stale-source",
                    authored.resolve("Different.sarga") to null,
                )
            for ((uri, digest) in cases) {
                gallery(listOf(board), issues = listOf(IntellijProjectTargetDiagnostic(target, listOf(unavailable))))
                interact { controls.gallery(workspace, source = uri, sourceDigest = digest) }
                val listed = item(window)
                assertEquals("Project Storyboards", listed.label)
                assertTrue(listed.details.contains("Sarga reported no storyboards for this selection."))
                assertTrue(listed.details.contains(unavailable.description()))
            }
        }

    fun testBoardOpenRejectsReplacedRevisionReceiptAndAmbiguousShot() {
        val cases =
            listOf(
                Triple(
                    board.copy(board = ref.copy(identity = "replacement")),
                    first.id,
                    "Sarga returned a different storyboard. Open the current gallery.",
                ),
                Triple(board.copy(revision = "arrival-r10"), first.id, "The selected board revision changed."),
                Triple(board.copy(shots = listOf(last)), first.id, "The selected shot is no longer in this board."),
                Triple(
                    board.copy(shots = listOf(first, first.copy(title = "Duplicate shot"))),
                    first.id,
                    "The selected shot is no longer in this board.",
                ),
            )
        for ((entry, id, note) in cases) {
            opened(entry, expected = ref)
            val problem = interact { runCatching { controls.open(ref, id, board.revision) }.exceptionOrNull() }
            assertEquals(note, problem?.message)
        }
    }

    fun testNestedAndUnresolvedEditorialGroupsKeepTheirRecordedOrderWithoutDuplicatingShots() =
        withEvidenceWindow { window ->
            val groups =
                listOf(
                    StoryboardGroup("sequence", "Sequence", null, listOf(first.id), "Main sequence"),
                    StoryboardGroup("sub", "Nested sequence", "sequence", listOf(last.id), ""),
                    StoryboardGroup("alternate", "Alternate take", "missing-parent", emptyList(), ""),
                )
            val published = board.copy(shots = listOf(last, first), groups = groups)
            opened(published)
            interact { controls.open(ref) }
            val outline = item(window)
            assertEquals(listOf("Sequence", "Alternate take"), outline.children.map { it.label })
            val sequence = outline.children.first()
            assertEquals(listOf("Enter the courtyard · entry", "Nested sequence"), sequence.children.map { it.label })
            assertEquals(
                "Leave the courtyard · exit",
                sequence.children
                    .last()
                    .children
                    .single()
                    .label,
            )
            assertTrue(
                outline.children
                    .last()
                    .details
                    .contains("Parent · missing-parent"),
            )
        }

    fun testSelectedShotResultRecoversItsOwnPreviewFromTheProjectInventoryByIdAndDigest() =
        withEvidenceWindow { window ->
            val expected = receipt("new-entry", "exact")
            val replaced = expected.copy(identity = "replaced")
            val other = receipt("new-exit", "exit-digest")
            val retained = receipt("selected-existing", "older")
            val legacy = receipt("from-entry-pointer", "legacy")
            val sourceOnly = receipt("source-preview", "preview").copy(receiptId = null)
            val entry =
                first.copy(
                    media = listOf(retained),
                    savedPreviews = listOf(pin(expected, first.id), pin(sourceOnly, first.id)),
                )
            val exit = last.copy(media = listOf(other), savedPreviews = listOf(pin(other, last.id)))
            val listed =
                board.copy(
                    shots = listOf(entry, exit),
                    savedPreviews = listOf(pin(legacy, null).copy(entryId = first.id), pin(other, last.id)),
                )
            opened(listed)
            interact { controls.open(ref, first.id) }
            val selected = item(window)
            assertTrue(selected.label.contains(first.id))
            opened(listed)
            val available =
                listOf(replaced, other, expected, legacy).map {
                    ArtefactView(it, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
                }
            nativeReply(
                "projectResults",
                IntellijProjectViewPage(
                    available,
                    null,
                    "project-r9",
                    listOf(IntellijProjectTargetDiagnostic(target, listOf(unavailable))),
                ),
            ) {
                assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
            }
            interact { selected.actions.getValue("View Results")() }
            assertEquals("Storyboard Results", window.title())
            val output =
                (tree(window).model.root as DefaultMutableTreeNode)
                    .depthFirstEnumeration()
                    .toList()
                    .mapNotNull { ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref }
            assertEquals(setOf(retained, expected, legacy), output.toSet())
            val note = evidenceText(window, "Storyboard Results")
            assertTrue(note.contains("Entry · entry"))
            assertTrue(note.contains(unavailable.description()))
            assertTrue(note.contains(sourceOnly.uri.toString()))
        }

    fun testSavedStoryboardActionsRecheckTheExactRevisionBeforeUsingOldBoardCommands() =
        withEvidenceWindow { window ->
            opened(board)
            interact { controls.open(ref, first.id) }
            val chosen = item(window)
            for (action in listOf("View Results", "Storyboard Production")) {
                opened(board.copy(revision = "arrival-r10"))
                val problem = interact { runCatching { chosen.actions.getValue(action)() }.exceptionOrNull() }
                assertTrue(action, problem?.message.orEmpty().contains("storyboard changed"))
                assertEquals(first.title, window.title())
            }
        }

    private fun gallery(
        boards: List<StoryboardView>,
        issues: List<IntellijProjectTargetDiagnostic> = emptyList(),
    ) {
        nativeReply("projectStoryboards", IntellijProjectViewPage(boards, null, "project-r9", issues)) {
            assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
        }
    }

    private fun opened(
        result: StoryboardView,
        expected: ArtefactRef = result.board,
    ) {
        nativeReply("storyboard", result) { assertEquals(expected, decode<ArtefactRef>(it)) }
    }

    private fun receipt(
        id: String,
        digest: String,
    ): ArtefactRef =
        ArtefactRef(workspace.root.resolve("saved/$id"), "unreal.storyboard.media", digest, target, null, null, id)

    private fun pin(
        artefact: ArtefactRef,
        shot: String?,
    ): SavedStoryboardPreview =
        SavedStoryboardPreview(
            "arrival",
            board.revision,
            "entry-${artefact.receiptId}",
            shot,
            listOf(authored),
            StoryboardPreviewContent(artefact.uri, artefact.identity, artefact.receiptId, artefact.format),
            "action-r9",
            "unreal-sequence",
            "profile-r9",
            emptyMap(),
            "published",
            "current",
        )

    private fun ToolWindow.title(): String? = contentManager.selectedContent?.displayName

    private fun tree(window: ToolWindow): Tree =
        checkNotNull(
            UIUtil.findComponentOfType(checkNotNull(window.contentManager.selectedContent).component, Tree::class.java),
        )

    private fun item(window: ToolWindow): IntellijStoryboardItem =
        (
            (
                tree(
                    window,
                ).lastSelectedPathComponent ?: tree(
                    window,
                ).model.root
            ) as DefaultMutableTreeNode
        ).userObject as IntellijStoryboardItem
}
