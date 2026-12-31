package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijStoryboardActionSelectionReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijStoryboards>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val source = ref("storyboards/Arrival.sarga", "storyboard-source")
    private val image = ref("plates/beacon.png", "png")
    private val audio = ref("tracks/arrival.wav", "wav")
    private val animatic = ref("arrivals/beacon", "unreal.storyboard.media", "retained-animatic")
    private val shot =
        StoryboardShot(
            "entry",
            "Enter the courtyard",
            0,
            Duration.ofSeconds(2),
            Duration.ofSeconds(5),
            emptyList(),
            emptyList(),
            listOf(image),
            null,
        )
    private val board = StoryboardView(source, "Arrival", "arrival-r9", listOf(shot), listOf(audio))
    private val review = StoryboardActionReview("plan", "plan-r9", listOf(shot.id), listOf("entry-01"), "Arrival")
    private val selected =
        StoryboardAction(
            "render-animatic",
            "action-r9",
            board.revision,
            shot.id,
            "unreal-mac",
            ":course",
            emptyList(),
            review,
        )
    private val problem =
        Diagnostic("PROFILE_MISSING", "error", "Register the Course render profile.", null, null, null)

    fun testLinkedShotMediaUsesTheExactAuthoredStartWithoutRequestingAnUnrelatedReceipt() =
        withEvidenceWindow { window ->
            for (start in listOf(Duration.ofSeconds(2), null)) {
                val entry = shot.copy(start = start)
                opened(board.copy(shots = listOf(entry)))
                interact { controls.open(source, entry.id) }
                val panel = item(window)
                val attached = panel.children.single()
                assertEquals("beacon.png", attached.label)
                nativeReply("shotPreview", media(image)) { argument ->
                    assertEquals(
                        ShotPreview(source, entry.id, start ?: Duration.ZERO, image),
                        decode<ShotPreview>(argument),
                    )
                }
                interact { attached.actions.getValue("Open Linked Media")() }
                assertTrue(evidenceText(window, entry.title).contains(image.identity))
            }
        }

    fun testWholeBoardMediaRetainsItsOwnTargetOrTheOwningBoardTarget() =
        withEvidenceWindow { window ->
            val other = target.copy(module = ":audio", target = "mix")
            for (asset in listOf(audio.copy(target = other), audio.copy(target = null))) {
                opened(board.copy(outputs = listOf(asset)))
                interact { controls.open(source) }
                val item = item(window).children.last()
                assertEquals("arrival.wav", item.label)
                nativeReply("preview", media(asset)) {
                    assertEquals(
                        MediaRequest(asset.target ?: target, asset, null, null, null, null, null),
                        decode<MediaRequest>(it),
                    )
                }
                interact { item.actions.getValue("Open Linked Media")() }
                assertTrue(evidenceText(window, "Sarga Media").contains(asset.identity))
            }
        }

    fun testLinkedReceiptReopensOnlyItsExactOutputAndUsesWholeBoardAsTheOrigin() =
        withEvidenceWindow { window ->
            opened(board.copy(outputs = listOf(animatic)))
            interact { controls.open(source) }
            val linked = item(window).children.last()
            nativeReply("artefact", view(animatic)) { assertEquals(animatic, decode<ArtefactRef>(it)) }
            interact { linked.actions.getValue("Open Linked Media")() }
            val report = evidenceText(window, "Storyboard Linked Result")
            assertTrue(report.contains("Whole board"))
            assertTrue(report.contains(animatic.identity))
            assertTrue(report.contains(animatic.receiptId.orEmpty()))
        }

    fun testContextualSdkActionsOpenOnlyTheSelectedBoardOrShot() =
        withEvidenceWindow { window ->
            val scope = IntellijActionScope(workspace, source.uri, null, target.module, target)
            val covering =
                IntellijActionCandidate(
                    "Arrival",
                    target,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false,
                    null,
                    null,
                    IntellijEvidenceChoice(source, null, null, null, null, null, null, null, null, null),
                    null,
                    null,
                )
            val exact = covering.copy(evidence = checkNotNull(covering.evidence).copy(shotId = shot.id))
            opened(board)
            interact { controls.contextual("storyboard.open", scope, covering) }
            assertEquals("Arrival", window.contentManager.selectedContent?.displayName)
            assertFalse(item(window).actions.containsKey("Open Selected Shot"))

            opened(board)
            interact { controls.contextual("storyboard.open-shot", scope, exact) }
            assertTrue(item(window).actions.containsKey("Open Selected Shot"))
            assertTrue(item(window).label.contains(shot.title))
        }

    fun testContextualTimelineRefusesAnEntryMissingFromTheCurrentStoryboard() {
        val missing = IntellijEvidenceChoice(source, shot.id, null, null, null, null, null, null, null, null)
        val choice =
            IntellijActionCandidate(
                "Selected Timeline",
                target,
                null,
                null,
                null,
                null,
                null,
                false,
                null,
                null,
                missing,
                null,
                null,
            )
        opened(board.copy(shots = emptyList()))
        assertEquals(
            "The selected shot is no longer in this board.",
            failure {
                controls.contextual(
                    "storyboard.timeline",
                    IntellijActionScope(workspace, source.uri, null, target.module, target),
                    choice,
                )
            },
        )
    }

    fun testViewResultsReopensTheExactDigestForOnlyTheSelectedShot() =
        withEvidenceWindow { window ->
            val otherShot = shot.copy(id = "courtyard", position = 1, title = "Courtyard")
            val otherReceipt = ref("arrivals/courtyard", "unreal.storyboard.media", "retained-courtyard")
            val unrelated = ref("arrivals/unrelated", "unreal.storyboard.media", "retained-unrelated")
            val replaced = animatic.copy(identity = "replacement-with-same-receipt-id")
            val byShot = savedPreview(animatic, origin = shot.id, entry = "cut-01")
            val byEntry = savedPreview(animatic, origin = null, entry = shot.id)
            val authoredOnly = savedPreview(image, origin = shot.id, entry = "authored-still")
            val elsewhere = savedPreview(otherReceipt, origin = otherShot.id, entry = otherShot.id)
            val current =
                board.copy(
                    shots = listOf(shot.copy(savedPreviews = listOf(byShot, authoredOnly)), otherShot),
                    savedPreviews = listOf(byEntry, elsewhere, byShot),
                )
            opened(current)
            interact { controls.open(source, shot.id) }
            val results = item(window).actions.getValue("View Results")

            opened(current)
            val issue = IntellijProjectTargetDiagnostic(target, listOf(problem))
            nativeReply(
                "projectResults",
                IntellijProjectViewPage(
                    listOf(view(replaced), view(otherReceipt)),
                    "next",
                    "receipts-r9",
                    listOf(issue),
                ),
            ) {
                assertEquals(IntellijProjectViewQuery(workspace), decode<IntellijProjectViewQuery>(it))
            }
            nativeReply(
                "projectResults",
                IntellijProjectViewPage(listOf(view(unrelated), view(animatic)), null, "receipts-r9", emptyList()),
            ) {
                assertEquals(IntellijProjectViewQuery(workspace, cursor = "next"), decode<IntellijProjectViewQuery>(it))
            }
            interact { results() }

            assertEquals(listOf(animatic), resultRefs(window))
            val text = evidenceText(window, "Storyboard Results")
            assertTrue(text.contains("Entry · ${shot.id}"))
            assertTrue(text.contains("authored-still · current"))
            assertTrue(text.contains(problem.code))
            assertFalse(text.contains(otherReceipt.receiptId.orEmpty()))
        }

    fun testViewResultsKeepsAnAlreadyRetainedShotReceiptWithoutScanningTheProject() =
        withEvidenceWindow { window ->
            val current =
                board.copy(
                    shots =
                        listOf(
                            shot.copy(
                                media = listOf(image, animatic),
                                savedPreviews = listOf(savedPreview(animatic, shot.id, shot.id)),
                            ),
                        ),
                )
            opened(current)
            interact { controls.open(source, shot.id) }
            val results = item(window).actions.getValue("View Results")
            opened(current)
            interact { results() }

            assertEquals(listOf(animatic), resultRefs(window))
            assertTrue(evidenceText(window, "Storyboard Results").contains("Entry · ${shot.id}"))
        }

    fun testViewResultsRejectsTheReviewedBoardAfterItsRevisionOrShotChanges() =
        withEvidenceWindow { window ->
            opened(board)
            interact { controls.open(source, shot.id) }
            val retained = checkNotNull(window.contentManager.selectedContent)
            val results = item(window).actions.getValue("View Results")

            opened(board.copy(revision = "arrival-r10"))
            assertEquals("The storyboard changed. Open the current revision.", failure(results))
            opened(board.copy(shots = emptyList()))
            assertEquals("The selected shot is no longer in this board.", failure(results))
            assertSame(retained, window.contentManager.selectedContent)
        }

    fun testStoryboardSummaryPreservesDetailedShotInstructionsAndReadingOrder() {
        val span =
            aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan(
                source.uri,
                5,
                aurora.dreamiverse.sarga.ide.contract.shared.contracts
                    .Range(7, 12),
                "source-r9",
            )
        val resolved =
            shot.copy(
                panelId = "courtyard-wide",
                source = span,
                start = java.time.Duration.ofSeconds(2),
                length = java.time.Duration.ofMillis(750),
                annotations = listOf("Use the low courtyard angle."),
                notes = linkedMapOf("Camera" to "slow track left", "Lighting" to "lanterns fade"),
                dialogueLinkIds = listOf("arrival-line"),
                cues = listOf("gate-music"),
                cueTiming = listOf("Music follows the landing."),
                resolvedRange =
                    aurora.dreamiverse.sarga.ide.contract.shared.contracts
                        .StoryboardTickRange(48, 66),
                resolvedCues =
                    listOf(
                        aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition(
                            "gate-music",
                            "score",
                            54,
                            6,
                        ),
                    ),
                media = listOf(image, animatic),
            )
        val last =
            resolved.copy(
                id = "fade",
                title = "Fade",
                position = resolved.position + 1,
                media = emptyList(),
                source = null,
                panelId = null,
                start = null,
                length = null,
                resolvedRange = null,
                notes = emptyMap(),
                dialogueLinkIds = emptyList(),
                annotations = emptyList(),
                cues = emptyList(),
                cueTiming = emptyList(),
                resolvedCues = emptyList(),
            )
        val out = storyboardSummary(board.copy(description = "A return at sunset.", shots = listOf(last, resolved)))
        val rows = out.lines()
        assertTrue(rows.contains("A return at sunset."))
        val firstTitle = "${resolved.title} · ${resolved.id} · Reading order ${resolved.position}"
        val lastTitle = "Fade · fade · Reading order ${last.position}"
        val first = rows.indexOf(firstTitle)
        val end = rows.indexOf(lastTitle)
        assertTrue(first >= 0 && end > first)
        assertEquals(
            listOf(
                "Panel · courtyard-wide",
                "Source · ${source.uri}",
                "Start · PT2S",
                "Hold · PT0.75S",
                "Ticks 48 to 66 (exclusive)",
                "Camera · slow track left",
                "Lighting · lanterns fade",
                "Use the low courtyard angle.",
                "Dialogue · arrival-line",
                "Cue · gate-music",
                "Music follows the landing.",
                "gate-music · score · tick 54",
                "Linked media · png · ${image.uri}",
                "Linked media · unreal.storyboard.media · retained-animatic",
            ),
            rows.subList(first + 1, end).filter(String::isNotBlank),
        )
        assertTrue(rows.drop(end + 1).all(String::isBlank))
    }

    private fun savedPreview(
        ref: ArtefactRef,
        origin: String?,
        entry: String,
    ) = SavedStoryboardPreview(
        "arrival",
        board.revision,
        entry,
        origin,
        listOf(source.uri),
        StoryboardPreviewContent(ref.uri, ref.identity, ref.receiptId, ref.format),
        "review-r9",
        "unreal-mac",
        "profile-r9",
        emptyMap(),
        "arrival-render",
        "current",
    )

    private fun resultRefs(window: ToolWindow): List<ArtefactRef> {
        val content = checkNotNull(window.contentManager.selectedContent)
        assertEquals("Storyboard Results", content.displayName)
        val tree = checkNotNull(UIUtil.findComponentOfType(content.component, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root.depthFirstEnumeration().toList().mapNotNull { node ->
            ((node as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
        }
    }

    private fun discoverStandalone(current: StoryboardView) {
        nativeReject(
            "openPresentationProject",
            Diagnostic(
                "PRESENTATION_PROJECT_UNAVAILABLE",
                "error",
                "This workspace uses the SDK storyboard route.",
                null,
                null,
                null,
            ),
        )
        val model =
            TargetModel(
                target,
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                CapabilitySet(emptySet(), emptyMap(), "registered"),
            )
        nativeRead("openProject", ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList()))
        nativeReply("storyboards", Page(listOf(current), null, "boards-r9")) {
            assertEquals(BoardList(target, null), decode<BoardList>(it))
        }
        select("Sarga Storyboard") { labels ->
            assertEquals(listOf("${current.title} · ${current.revision}"), labels)
            labels.single()
        }
    }

    private fun opened(value: StoryboardView) {
        nativeReply("storyboard", value) { assertEquals(value.board, decode<ArtefactRef>(it)) }
    }

    private fun actions(choices: List<StoryboardAction>) {
        nativeReply("storyboardActions", choices) {
            assertEquals(StoryboardActionQuery(source, shot.id), decode<StoryboardActionQuery>(it))
        }
    }

    private fun item(window: ToolWindow): IntellijStoryboardItem {
        val tree =
            checkNotNull(
                UIUtil.findComponentOfType(
                    checkNotNull(window.contentManager.selectedContent).component,
                    Tree::class.java,
                ),
            )
        return (tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject as IntellijStoryboardItem
    }

    private fun ref(
        path: String,
        format: String,
        id: String? = null,
    ): ArtefactRef = ArtefactRef(workspace.root.resolve(path), format, "digest-$path", target, null, null, id)

    private fun media(ref: ArtefactRef): MediaView =
        MediaView(
            ref,
            null,
            ref.format,
            CapabilitySet(emptySet(), emptyMap(), "registered"),
            null,
            null,
            emptyList(),
            emptyList(),
        )

    private fun view(ref: ArtefactRef): ArtefactView =
        ArtefactView(ref, emptyMap(), emptyList(), emptyList(), null, false, emptyList())

    private fun failure(action: suspend () -> Unit): String? =
        interact { runCatching { action() }.exceptionOrNull()?.message }
}
