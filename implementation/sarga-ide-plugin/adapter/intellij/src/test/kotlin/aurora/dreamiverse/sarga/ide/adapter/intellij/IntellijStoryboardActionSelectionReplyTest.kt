package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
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

    fun testStoryboardProductionRejectsMissingWrongShotAndStaleUnreviewedActions() {
        val missing = IntellijEvidenceChoice(source, shot.id, null, null, null, null, null, null, null, null)
        assertEquals("Select an exact SDK storyboard action.", failure { controls.reviewProduction(missing) })
        for (offered in listOf(
            selected.copy(boardRevision = "arrival-r8"),
            selected.copy(shotId = null),
            selected.copy(shotId = "exit"),
        )) {
            opened(board)
            assertEquals(
                "The storyboard or selected shot changed. Open the current storyboard.",
                failure { controls.reviewProduction(missing.copy(storyboardAction = offered)) },
            )
        }
        val variations =
            listOf(
                emptyList(),
                listOf(selected, selected),
                listOf(selected.copy(prerequisites = listOf(problem))),
                listOf(selected.copy(revision = "action-r10")),
            )
        for (options in variations) {
            opened(board)
            actions(options)
            assertEquals(
                "The storyboard production action changed. Review the current SDK action.",
                failure { controls.reviewProduction(missing.copy(storyboardAction = selected)) },
            )
        }
    }

    fun testProductionPickerReportsAllSdkPrerequisitesOrTheEmptyActionList() {
        val another = Diagnostic("MODEL_REQUIRED", "error", "Build the authored course model.", null, null, null)
        val variations =
            listOf(
                emptyList<StoryboardAction>() to
                    "The installed SDK has no production action for this storyboard selection.",
                listOf(selected.copy(prerequisites = listOf(problem))) to problem.description(),
                listOf(
                    selected.copy(prerequisites = listOf(problem)),
                    selected.copy(id = "cutscene", prerequisites = listOf(another)),
                ) to
                    listOf(problem, another).joinToString("\n", transform = Diagnostic::description),
            )
        for ((reported, message) in variations) {
            opened(board)
            actions(reported)
            assertEquals(message, failure { controls.chooseProduction(board, shot.id) })
        }
    }

    fun testProductionPickerShowsOnlyEligibleExactActionsAndRespectsCancellation() {
        opened(board)
        actions(listOf(selected, selected.copy(id = "invalid", prerequisites = listOf(problem))))
        select("SDK Storyboard Action", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("render-animatic · unreal-mac · :course"), labels)
            labels.single()
        }
        withReview({ note -> error("Cancelled production reached approval: $note") }) {
            interact { controls.chooseProduction(board, shot.id) }
        }
    }

    fun testSuccessfulProviderReplyRetainsItsOwnProductionEvenWhenNextReviewIsDeclined() =
        withEvidenceWindow { window ->
            val evidence = IntellijEvidenceChoice(source, shot.id, selected, null, null, null, null, null, null, null)
            opened(board)
            actions(listOf(selected))
            nativeReply("produceBoard", listOf(animatic)) {
                val result = decode<WorkflowInput<StoryboardProductionRequest>>(it).input
                assertEquals(source, result.board)
                assertEquals(selected, result.action)
                assertEquals("storyboard.run", result.grant.action)
            }
            withReview({ note ->
                assertTrue(note.contains("Sequence Arrival") && note.contains("Entry · entry-01"))
                Messages.YES
            }) { interact { controls.reviewProduction(evidence) } }
            val shown = evidenceText(window, "Storyboard Outputs")
            assertTrue(shown.contains(animatic.identity))
            opened(board)
            actions(listOf(selected))
            withReview({ Messages.NO }) { interact { controls.reviewProduction(evidence) } }
            assertEquals(shown, evidenceText(window, "Storyboard Outputs"))
        }

    fun testStandaloneStoryboardPreviewUsesWholeBoardOutputWithoutQueryingAShot() =
        withEvidenceWindow { window ->
            discoverStandalone(board)
            opened(board)
            select("Preview Storyboard") { choices ->
                assertEquals(listOf("Enter the courtyard · entry", "Whole-board outputs"), choices)
                choices.last()
            }
            nativeReply("preview", media(audio)) {
                assertEquals(MediaRequest(target, audio, null, null, null, null, null), decode<MediaRequest>(it))
            }
            interact { project.service<IntellijCreativeViews>().storyboard(null, run = false) }
            assertTrue(evidenceText(window, "Arrival").contains(audio.identity))
        }

    fun testStandaloneStoryboardDoesNotInferACoverWhenTheSelectedShotHasMultipleMedia() =
        withEvidenceWindow { window ->
            val withChoices = board.copy(shots = listOf(shot.copy(media = listOf(image, audio))))
            discoverStandalone(withChoices)
            opened(withChoices)
            select("Preview Storyboard") { it.first() }
            select("Shot Media") { choices ->
                assertEquals(listOf(image, audio).map { "${it.format} · ${it.identity} · ${it.uri}" }, choices)
                choices.last()
            }
            nativeReply("shotPreview", media(audio)) {
                assertEquals(ShotPreview(source, shot.id, checkNotNull(shot.start), audio), decode<ShotPreview>(it))
            }
            interact { project.service<IntellijCreativeViews>().storyboard(null, run = false) }
            assertTrue(evidenceText(window, shot.title).contains(audio.identity))
        }

    fun testStandaloneStoryboardCanCancelTheExactWholeBoardOutputChoice() =
        withEvidenceWindow { window ->
            val multiple = board.copy(outputs = listOf(audio, animatic))
            discoverStandalone(multiple)
            opened(multiple)
            select("Preview Storyboard") { it.last() }
            select("Storyboard Outputs", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(audio, animatic).map { "${it.format} · ${it.identity} · ${it.uri}" }, labels)
                labels.last()
            }
            interact { project.service<IntellijCreativeViews>().storyboard(null, run = false) }
            assertTrue(evidenceText(window, board.title).contains("Enter the courtyard"))
        }

    fun testStandaloneStoryboardOmitsTheWholeBoardChoiceWhenNoBoardOutputsExist() =
        withEvidenceWindow { window ->
            val noOutputs = board.copy(outputs = emptyList())
            discoverStandalone(noOutputs)
            opened(noOutputs)
            select("Preview Storyboard", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Enter the courtyard · entry"), labels)
                labels.single()
            }
            interact { project.service<IntellijCreativeViews>().storyboard(null, run = false) }
            assertTrue(evidenceText(window, board.title).contains(board.revision))
        }

    fun testStandaloneProductionScopeReopensTheExactReviewedBoardAndShot() =
        withEvidenceWindow { window ->
            discoverStandalone(board)
            opened(board)
            select("Storyboard Production Scope") { labels ->
                assertEquals(listOf("Whole board", "Enter the courtyard · entry"), labels)
                labels.last()
            }
            opened(board)
            actions(listOf(selected))
            select("SDK Storyboard Action") { it.single() }
            withReview({ note ->
                assertTrue(note.contains("Enter the courtyard") && note.contains("Sequence Arrival"))
                Messages.NO
            }) { interact { project.service<IntellijCreativeViews>().storyboard(null, run = true) } }
            assertTrue(evidenceText(window, board.title).contains(board.revision))
        }

    private fun discoverStandalone(current: StoryboardView) {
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
        nativeReply("storyboard", value) { assertEquals(source, decode<ArtefactRef>(it)) }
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
