package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon

internal class IntellijSavedMediaReviewTest : IntellijSdkPlatformTestCase() {
    private val media get() = IntellijMediaViews(requests, project.service())
    private val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")

    fun testExactSavedFrameOpensUnderTheVerifiedBundleAndKeepsItsDigest() {
        val bundle = retainedBundle()
        val track = retainedTrack(bundle)
        val rendered = interact { media.savedStoryboardFrame(track, track.clock.start) }
        val view = interact { media.savedStoryboardMedia(bundle.copy(savedFrame = frame)) }
        val expected = checkNotNull(view.preview)
        val path = Path.of(checkNotNull(rendered.image).description)
        assertEquals(Path.of(expected.uri), path)
        assertTrue(path.startsWith(Path.of(bundle.source.uri)))
        assertEquals(expected.identity, storyboardFileDigest(path))
        assertTrue(rendered.status.contains(expected.identity))
    }

    fun testFrameOutsideSavedIntervalsIsRejectedBeforeLookingUpAnImage() {
        val bundle = retainedBundle()
        val track = retainedTrack(bundle)
        val missing = track.clock.last + 1
        assertEquals(
            "Frame $missing is outside the saved intervals.",
            failure { media.savedStoryboardFrame(track, missing) },
        )
    }

    fun testSavedFrameLookupUsesTheProductOriginAndQualifiedTimelineClock() {
        val track = retainedTrack(retainedBundle())
        assertEquals(frame, track.frame(track.clock.start))
        assertEquals(frame.copy(ordinal = 3), track.frame(track.clock.start + 3))
        assertEquals(24L, track.timelinePosition(50, 2, 48))
        assertNull(track.timelinePosition(50, 0, 48))
        assertNull(track.timelinePosition(50, 2, 120))
    }

    fun testLocalMediaVerificationRejectsRemoteDecoratedAndChangedFileReferences() {
        val bundle = retainedBundle()
        val saved = interact { media.savedStoryboardMedia(bundle.copy(savedFrame = frame)) }
        val image = checkNotNull(saved.preview)
        val expected = Path.of(image.uri)
        assertEquals(expected, interact { media.verifiedStoryboardFile(image) })
        val invalid =
            listOf(
                image.copy(uri = URI("https://example.invalid/course.png")),
                image.copy(uri = URI("file://remote/course.png")),
                image.copy(uri = URI(image.uri.toASCIIString() + "?name=untested")),
                image.copy(uri = URI(image.uri.toASCIIString() + "#frame")),
                image.copy(uri = bundle.source.uri),
                image.copy(uri = expected.resolveSibling("missing-frame.png").toUri()),
                image.copy(identity = "0".repeat(64)),
            )
        for (ref in invalid) {
            assertNull(ref.uri.toString(), interact { media.verifiedStoryboardFile(ref) })
        }
    }

    fun testExplicitFramePreviewSkipsTheFramePickerAndShowsTheReceiptMetadata() {
        val request = retainedBundle().copy(savedFrame = frame)
        withWindow { window ->
            withInput({ error("Explicit frame unexpectedly opened: $it") }) {
                interact { media.preview(request) }
            }
            val tab = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Media", tab.displayName)
            val label = checkNotNull(UIUtil.findComponentOfType(tab.component, JBLabel::class.java))
            val image = label.icon as ImageIcon
            assertTrue(image.iconWidth > 0)
            assertTrue(Path.of(image.description).startsWith(Path.of(request.source.uri)))
            val text = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
            assertTrue(text.text.contains(request.source.identity))
            assertFalse(text.isEditable)
        }
    }

    fun testCancellingSavedFrameSelectionPreservesTheCurrentMediaTab() {
        val request = retainedBundle()
        withWindow { window ->
            interact { project.service<IntellijEvidenceViews>().show("Previous Evidence", "Saved viewport") }
            val previous = window.contentManager.selectedContent
            withInput({ prompt ->
                when {
                    "declared product ID" in prompt -> "main"
                    "frame ordinal" in prompt -> null
                    else -> error("Unexpected frame query: $prompt")
                }
            }) { interact { media.preview(request) } }
            assertSame(previous, window.contentManager.selectedContent)
        }
    }

    fun testReviewedHandoffReturnsTheSdkQualifiedToolForTheExactFrame() {
        val request = retainedBundle()
        val selected = MediaHandoffSelection(request.source, frame)
        val plan = interact { requests.query<MediaHandoffPlan>(selected, SargaWorkflowServer::mediaHandoff) }
        assertEquals(selected, plan.selection)
        assertNotNull(plan.review)
        assertEquals(plan.tools.single(), interact { media.storyboardHandoff(request, frame) })
    }

    fun testNativeHandoffRejectsASupersededApplicationPinBeforeApproval() {
        val request = retainedBundle().copy(savedFrame = frame)
        val pinned = checkNotNull(interact { media.storyboardHandoff(request, frame) })
        withApproval({ error("A changed tool revision unexpectedly asked for approval: $it") }) {
            assertEquals(
                "The reviewed native media selection changed. Open the saved result again.",
                failure { media.openNative(request, pinned.copy(revision = "superseded-tool-revision")) },
            )
        }
    }

    fun testDeclinedExplicitHandoffShowsTheExactToolProfileAndFrameWithoutLaunching() {
        val request = retainedBundle().copy(savedFrame = frame)
        val tool = checkNotNull(interact { media.storyboardHandoff(request, frame) })
        var approvedPrompt: String? = null
        withWindow { window ->
            val previous = window.contentManager.selectedContent
            withApproval({ prompt ->
                approvedPrompt = prompt
                Messages.NO
            }) {
                withInput({ error("Explicit handoff frame unexpectedly opened a picker: $it") }) {
                    interact { media.openNative(request, tool) }
                }
            }
            assertSame(previous, window.contentManager.selectedContent)
        }
        val prompt = checkNotNull(approvedPrompt)
        assertTrue(prompt.contains(request.source.uri.toString()))
        assertTrue(prompt.contains("frame ordinal 0 from main"))
        assertTrue(prompt.contains("${tool.id} (${tool.profile})"))
    }

    fun testCancellingNativeFrameSelectionDoesNotRequestHandoffApproval() {
        val request = retainedBundle()
        var frameAsked = false
        withApproval({ error("Cancelled native frame unexpectedly asked for approval: $it") }) {
            withInput({ prompt ->
                when {
                    "declared product ID" in prompt -> {
                        "main"
                    }

                    "frame ordinal" in prompt -> {
                        frameAsked = true
                        null
                    }

                    else -> {
                        error("Unexpected native handoff query: $prompt")
                    }
                }
            }) { interact { media.openNative(request) } }
        }
        assertTrue(frameAsked)
    }

    fun testUnavailableFrameDoesNotOfferANativeApplication() {
        val request = retainedBundle()
        val missing = frame.copy(ordinal = 100)
        assertNull(interact { media.storyboardHandoff(request, missing) })
    }

    fun testNativeHandoffForAnUnavailableFrameCannotRequestApproval() {
        val request = retainedBundle()
        val missing = frame.copy(ordinal = 100)
        val selected = MediaHandoffSelection(request.source, missing)
        val expected =
            interact { runCatching { requests.query<MediaHandoffPlan>(selected, SargaWorkflowServer::mediaHandoff) } }
        val reason =
            expected.fold(
                onSuccess = { plan ->
                    assertEmpty(plan.tools)
                    checkNotNull(plan.prerequisites.firstOrNull()).message
                },
                onFailure = { problem -> checkNotNull(problem.message) },
            )
        withApproval({ error("Unavailable frame unexpectedly asked for approval: $it") }) {
            assertEquals(reason, failure { media.openNative(request.copy(savedFrame = missing)) })
        }
    }

    private fun retainedBundle(): MediaRequest {
        val dir = environmentPath("SARGA_INTELLIJ_MEDIA_EVIDENCE")
        val record = JsonParser.parseString(Files.readString(dir.resolve("fixture-receipts.json"))).asJsonObject
        val root = Path.of(record.get("project").asString)
        val receipt = record.getAsJsonObject("rendered")
        val expected = receipt.get("receiptId").asString
        val format = receipt.get("format").asString
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val owner = snapshot.targets.single { it.ref.target == "main" }.ref
        val saved = interact { readSavedArtefacts(requests, owner, format) }.single { it.ref.receiptId == expected }
        assertTrue("The retained SDK media fixture must be current.", saved.isAvailable())
        return MediaRequest(owner, saved.ref, null, null, null, null, null)
    }

    private fun retainedTrack(bundle: MediaRequest): IntellijStoryboardFrameSource {
        val evidence = environmentPath("SARGA_INTELLIJ_MEDIA_EVIDENCE")
        val wire = JsonParser.parseString(Files.readString(evidence.resolve("fresh-options.jsonl"))).asJsonObject
        val choice =
            wire
                .getAsJsonObject("result")
                .getAsJsonArray("items")
                .single()
                .asJsonObject
        val source = choice.getAsJsonObject("sourceReceipt").get("receiptId").asString
        val published =
            interact { readSavedArtefacts(requests, bundle.target, bundle.source.format) }
                .single { it.ref == bundle.source }
        assertTrue(source in published.dependencyReceiptIds)
        val timebase = decode<MediaTimebase>(choice.get("clock"))
        val ranges = decode<List<MediaRange>>(choice.get("allowedRanges"))
        val clock = checkNotNull(IntellijPlaybackClock.create(timebase, ranges))
        val product = choice.get("productId").asString
        val selected = bundle.copy(variant = choice.get("passId").asString, profile = choice.get("profileId").asString)
        return IntellijStoryboardFrameSource(selected, clock, product, 2, 48)
    }

    private fun failure(execute: suspend () -> Any?): String? =
        interact { runCatching { execute() }.exceptionOrNull()?.message }

    private fun withWindow(exercise: (ToolWindow) -> Unit) {
        val manager = ToolWindowManager.getInstance(project)
        val existing = manager.getToolWindow("Sarga")
        val window = existing ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (existing == null) manager.unregisterToolWindow("Sarga")
        }
    }

    private fun withInput(
        answer: (String) -> String?,
        exercise: () -> Unit,
    ) {
        val previous = TestDialogManager.setTestInputDialog { prompt -> answer(prompt) }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestInputDialog(previous)
        }
    }

    private fun withApproval(
        answer: (String) -> Int,
        exercise: () -> Unit,
    ) {
        val previous = TestDialogManager.setTestDialog { prompt -> answer(prompt) }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }
}
