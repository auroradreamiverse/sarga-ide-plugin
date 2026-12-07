package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI
import java.util.concurrent.CompletableFuture

internal class IntellijNativeMediaReplyTest : IntellijNativeReplyTestCase() {
    private val media get() = IntellijMediaViews(requests, project.service())
    private val workspace = WorkspaceRef("course", URI("file:///retained-course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-r9", SourceDialect.KOTLIN)
    private val source = ref("course-lighting", "sarga.blender.native-asset-bundle")
    private val frame = ref("rendered-frame-8", "sarga.blender.rendered-frame-files")
    private val base = MediaRequest(target, source, null, 8, 8, null, null)
    private val range = MediaRange("frames", 8, 9)
    private val review = MediaReview("selected-render", "render-r9")
    private val option =
        MediaRenderChoice(
            "render-main",
            "render-r9",
            "graph-r9",
            "input-r9",
            "beauty",
            "main",
            listOf("beauty"),
            "sarga.blender.render-tool",
            "profile-r9",
            MediaTimebase("arrival-edit", "frames", 1, 24),
            listOf(range),
            listOf("png"),
            emptyList(),
            null,
        )

    fun testApprovedRenderKeepsTheExactProductAndRetainsReusedEvidence() =
        withEvidenceWindow { window ->
            chooseProduct()
            nativeExchange("render") { payload ->
                val request = decode<WorkflowInput<MediaRequest>>(payload)
                assertRenderSelection(request.input)
                val result = outcome(request.input, "reused")
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "frame-8",
                            100,
                            result.outputs,
                            emptyList(),
                            wireJson.toJsonTree(result),
                            OperationPhase.REUSED,
                            "render-op",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(result))
            }
            approveRender { interact { media.render(base) } }
            val text = evidenceText(window, "Render Evidence")
            assertTrue(text.contains("8–8 · reused"))
            assertTrue(text.contains("Operation status  reused"))
            assertTrue(text.contains(frame.identity))
        }

    fun testCancelledRenderRetainsTheLastPublishedFrameAndItsReportedState() =
        withEvidenceWindow { window ->
            chooseProduct()
            val issue =
                Diagnostic("RENDER_CANCELLED", "warning", "The requested frame range was cancelled.", null, null, null)
            nativeExchange("render") { payload ->
                val request = decode<WorkflowInput<MediaRequest>>(payload)
                assertRenderSelection(request.input)
                val partial = outcome(request.input, "produced")
                assertTrue(
                    requests.progress(
                        request.progressToken,
                        SargaProgress(
                            "frame-8",
                            80,
                            partial.outputs,
                            listOf(issue),
                            wireJson.toJsonTree(partial),
                            OperationPhase.RUNNING,
                            "render-op",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(null, listOf(issue), OperationPhase.CANCELLED))
            }
            val error = approveRender { interact { runCatching { media.render(base) }.exceptionOrNull() } }
            assertEquals("Sarga operation cancelled.", error?.message)
            val text = evidenceText(window, "Render Evidence")
            assertTrue(text.contains("Operation status  cancelled"))
            assertTrue(text.contains("8–8 · produced"))
            assertTrue(text.contains(issue.message))
        }

    fun testRejectedRenderDoesNotInventAFrameReceipt() =
        withEvidenceWindow { window ->
            chooseProduct()
            val problem =
                Diagnostic("RENDER_PROFILE_LOST", "error", "The renderer profile is unavailable.", null, null, null)
            nativeReject(
                "render",
                problem,
            ) { payload -> assertRenderSelection(decode<WorkflowInput<MediaRequest>>(payload).input) }
            val error = approveRender { interact { runCatching { media.render(base) }.exceptionOrNull() } }
            assertEquals(problem.description(), error?.message)
            val text = evidenceText(window, "Render Evidence")
            assertTrue(text.contains("Operation status  failed"))
            assertFalse(text.contains(frame.identity))
        }

    fun testDeclinedRenderIntervalNeverStartsTheNativeOperation() =
        withEvidenceWindow { window ->
            chooseProduct()
            val before = window.contentManager.selectedContent
            withReview({ prompt ->
                assertTrue(prompt.startsWith("Render ${source.identity} from 8 through 8"))
                Messages.NO
            }) { interact { media.render(base) } }
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testCancellingNativeProductSelectionNeverRequestsAnIntervalReview() =
        withEvidenceWindow { window ->
            nativeReply("renderOptions", listOf(option))
            select("Sarga Render Product and Profile", DialogWrapper.CANCEL_EXIT_CODE) { options -> options.single() }
            val before = window.contentManager.selectedContent
            withReview({ error("A cancelled product unexpectedly requested approval: $it") }) {
                interact { media.render(base) }
            }
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testNativeHandoffSendsTheReviewedFrameAndPresentsTheReturnedLocator() =
        withEvidenceWindow { window ->
            val selected = SavedMediaFrame("beauty", "blender-tool", 8, "main")
            val nativeTool = MediaHandoffTool("Blender", "blender-tool", "tool-r9")
            val plan =
                MediaHandoffPlan(MediaHandoffSelection(frame, selected), "png", listOf(nativeTool), emptyList(), review)
            val locator = URI("sarga://retained-media/frame-8")
            nativeReply(
                "mediaHandoff",
                plan,
            ) { body -> assertEquals(plan.selection, decode<MediaHandoffSelection>(body)) }
            nativeReply("openMedia", locator) { body ->
                val approved = decode<ReviewedMediaHandoff>(body)
                assertEquals(plan, approved.plan)
                assertEquals("media.open-native", approved.grant.action)
                assertEquals(target.graphFingerprint, approved.grant.selectionFingerprint)
            }
            withReview({ message ->
                assertTrue(message.contains("frame ordinal 8 from main"))
                assertTrue(message.contains("Blender (blender-tool)"))
                Messages.YES
            }) { interact { media.openNative(base.copy(source = frame, savedFrame = selected), nativeTool) } }
            assertEquals("Blender\n$locator", evidenceText(window, "Native Media"))
        }

    private fun chooseProduct() {
        nativeReply("renderOptions", listOf(option)) { payload ->
            val discovery = decode<MediaRequest>(payload)
            assertEquals(source, discovery.source)
            assertNull(discovery.firstFrame)
            assertNull(discovery.lastFrame)
            assertNull(discovery.renderChoice)
        }
        select("Sarga Render Product and Profile") { options ->
            options.single().also { label -> assertEquals("main · sarga.blender.render-tool · beauty", label) }
        }
        nativeReply("renderOptions", listOf(option.copy(review = review))) { payload ->
            val interval = decode<MediaRequest>(payload)
            assertEquals(source, interval.source)
            assertEquals(8L, interval.firstFrame)
            assertEquals(8L, interval.lastFrame)
            assertEquals(option, interval.renderChoice)
            assertNull(interval.grant)
        }
    }

    private fun <T> approveRender(exercise: () -> T): T =
        withReview({ prompt ->
            assertTrue(prompt.contains(source.identity))
            assertTrue(prompt.contains("from 8 through 8"))
            assertTrue(prompt.contains("product main, profile sarga.blender.render-tool"))
            Messages.YES
        }, exercise)

    private fun assertRenderSelection(request: MediaRequest) {
        assertEquals(source, request.source)
        assertEquals(8L, request.firstFrame)
        assertEquals(8L, request.lastFrame)
        assertEquals(option.copy(review = review), request.renderChoice)
        assertEquals("media.render", request.grant?.action)
    }

    private fun outcome(
        request: MediaRequest,
        state: String,
    ) = RenderResult(
        request,
        listOf(frame),
        emptyList(),
        emptyList(),
        listOf(MediaFrameOutcome(range, state, frame, emptyList())),
    )

    private fun ref(
        id: String,
        format: String,
    ) = ArtefactRef(workspace.root.resolve("receipts/$id"), format, "$id-digest", target, "course", null, id)
}
