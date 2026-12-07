package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import java.awt.image.BufferedImage
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO

internal class IntellijFrameEvidenceReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijMediaViews(requests, project.service<IntellijEvidenceViews>())
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val clock = checkNotNull(IntellijPlaybackClock.timeline(24, listOf(8L..11L, 15L..16L)))
    private val imageFormat = "image/png"
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val native = MediaHandoffTool("Blender", "render-tool", "blender-r9")
    private val review = MediaReview("native-frame-review", "r9")
    private val problem =
        Diagnostic("FRAME_UNAVAILABLE", "error", "Publish the retained frame again.", null, null, null)

    fun testOpensExactUnrealFrameNumbersAndBlenderProductOrdinalsInsideVerifiedBundles() =
        withFrames { fixture ->
            for (format in listOf("unreal.storyboard.media", "sarga.blender.rendered-frame-files")) {
                val track = fixture.track(format)
                val image = fixture.image
                preview(requestFor(track, 9), view(track.selection.source, image))
                val shown = interact { controls.savedStoryboardFrame(track, 9) }
                assertEquals("Frame 9 · ${image.identity}", shown.status)
                assertEquals(fixture.member.toString(), shown.image?.description)
                assertEquals(2, shown.image?.iconWidth)
                assertEquals(3, shown.image?.iconHeight)
            }
        }

    fun testFrameLookupRejectsPositionsInGapsAndOutsideTheReportedIntervalsBeforePreview() =
        withFrames { fixture ->
            val track = fixture.track()
            for (position in listOf(-1L, 0L, 7L, 12L, 13L, 14L, 17L, 200L)) {
                assertEquals(
                    "Frame $position is outside the saved intervals.",
                    failure { controls.savedStoryboardFrame(track, position) },
                )
            }
        }

    fun testFrameResultRequiresTheExactResourceAndPreservesTheProviderDiagnostic() =
        withFrames { fixture ->
            val track = fixture.track()
            val valid = view(track.selection.source, fixture.image)
            val cases =
                listOf(
                    valid.copy(preview = null) to "Frame 8 has no saved image.",
                    valid.copy(resource = null) to "Frame 8 has no saved image.",
                    valid.copy(resource = fixture.other.toUri()) to "Frame 8 has no saved image.",
                    valid.copy(preview = null, diagnostics = listOf(problem)) to problem.description(),
                    valid.copy(source = track.selection.source.copy(identity = "superseded")) to
                        "Sarga returned a different storyboard media receipt.",
                )
            for ((result, note) in cases) {
                preview(requestFor(track, 8), result)
                assertEquals(note, failure { controls.savedStoryboardFrame(track, 8) })
            }
        }

    fun testExistingFilesOutsideTheVerifiedBundleCannotBecomeItsFrame() =
        withFrames { fixture ->
            val track = fixture.track()
            val escaped = Files.createSymbolicLink(fixture.bundle.resolve("escape.png"), fixture.other)
            val cases =
                listOf(
                    fixture.image.copy(uri = fixture.other.toUri()),
                    fixture.image.copy(uri = fixture.bundle.toUri()),
                    fixture.image.copy(uri = escaped.toUri()),
                )
            for (returned in cases) {
                preview(requestFor(track, 8), view(track.selection.source, returned))
                assertEquals(
                    "The saved frame is outside its verified bundle.",
                    failure { controls.savedStoryboardFrame(track, 8) },
                )
            }
            val notDirectory =
                track.copy(
                    selection =
                        track.selection.copy(
                            source = track.selection.source.copy(uri = fixture.member.toUri()),
                        ),
                )
            preview(requestFor(notDirectory, 8), view(notDirectory.selection.source, fixture.image))
            assertEquals(
                "The saved frame is outside its verified bundle.",
                failure {
                    controls.savedStoryboardFrame(notDirectory, 8)
                },
            )
        }

    fun testFrameLookupRejectsDecoratedRemoteTamperedAndUndecodableImageLocators() =
        withFrames { fixture ->
            val track = fixture.track()
            val text =
                Files.writeString(
                    fixture.bundle.resolve("incorrect.png"),
                    "This is no longer the archived frame.",
                )
            val image = fixture.image
            val locations =
                listOf(
                    image.copy(uri = URI("https://course.invalid/frame.png")),
                    image.copy(uri = URI("file://foreign/course/frame.png")),
                    image.copy(uri = URI(image.uri.toString() + "?embedded=1")),
                    image.copy(uri = URI(image.uri.toString() + "#frame")),
                )
            for (bad in locations) {
                val expected = requestFor(track, 8)
                preview(expected, view(track.selection.source, bad))
                assertNotNull(failure { controls.savedStoryboardFrame(track, 8) })
            }
            for (bad in listOf(
                image.copy(identity = "stale-digest"),
                image.copy(format = "json"),
                image.copy(uri = text.toUri(), identity = storyboardFileDigest(text)),
            )) {
                preview(requestFor(track, 8), view(track.selection.source, bad))
                assertEquals(
                    "Frame 8 failed its saved image digest check.",
                    failure { controls.savedStoryboardFrame(track, 8) },
                )
            }
        }

    fun testStoryboardHandoffShowsOnlyAnExactQualifiedApplicationWithAReview() =
        withFrames { fixture ->
            val source = fixture.track().selection
            val frame = SavedMediaFrame("beauty", "render-tool", 0, "main")
            val selected = MediaHandoffSelection(source.source, frame)
            val approved = MediaHandoffPlan(selected, "png", listOf(native), emptyList(), review)
            handoff(selected, approved)
            assertEquals(native, interact { controls.storyboardHandoff(source, frame) })
            val variations =
                listOf(
                    approved.copy(tools = emptyList()),
                    approved.copy(tools = listOf(native, native.copy(id = "Unreal"))),
                    approved.copy(review = null),
                    approved.copy(prerequisites = listOf(problem)),
                    approved.copy(selection = selected.copy(source = source.source.copy(identity = "old-frames"))),
                    approved.copy(selection = selected.copy(frame = frame.copy(ordinal = 1))),
                )
            for (reply in variations) {
                handoff(selected, reply)
                assertNull(reply.toString(), interact { controls.storyboardHandoff(source, frame) })
            }
            nativeReject("mediaHandoff", problem) { assertEquals(selected, decode<MediaHandoffSelection>(it)) }
            assertNull(interact { controls.storyboardHandoff(source, frame) })
        }

    fun testNativeHandoffDoesNotInferAToolOrApplyAPlanForAnotherSavedFrame() =
        withFrames { fixture ->
            val ref = fixture.track().selection.source
            val frame = SavedMediaFrame("beauty", "render-tool", 1, "main")
            val selection = MediaHandoffSelection(ref, frame)
            val plan = MediaHandoffPlan(selection, "png", listOf(native), emptyList(), review)
            val selectionError = "The reviewed native media selection changed. Open the saved result again."
            val unavailable = "Sarga has no qualified native application for this selection."
            val cases =
                listOf(
                    plan.copy(review = null) to unavailable,
                    plan.copy(tools = emptyList()) to unavailable,
                    plan.copy(tools = listOf(native, native.copy(id = "Other"))) to unavailable,
                    plan.copy(prerequisites = listOf(problem)) to problem.message,
                    plan.copy(selection = selection.copy(frame = frame.copy(product = "other"))) to selectionError,
                    plan.copy(selection = selection.copy(source = ref.copy(identity = "stale"))) to selectionError,
                    plan.copy(tools = listOf(native.copy(revision = "r10"))) to selectionError,
                )
            for ((offered, expected) in cases) {
                handoff(selection, offered)
                val request = fixture.track().selection.copy(savedFrame = frame)
                val actual =
                    withReview({ note -> error("Invalid handoff reached approval: $note") }) {
                        failure { controls.openNative(request, native) }
                    }
                assertEquals(offered.toString(), expected, actual)
            }
        }

    fun testUnbundledMediaSendsNoInferredFrameAndRespectsDecliningTheNativeHandoff() =
        withFrames { fixture ->
            val file = fixture.image
            val request = fixture.track().selection.copy(source = file)
            val selection = MediaHandoffSelection(file)
            handoff(selection, MediaHandoffPlan(selection, "png", listOf(native), emptyList(), review))
            var inspected = false
            withReview({ note ->
                assertTrue(note.contains(file.uri.toString()) && note.contains(native.id))
                assertFalse(note.contains("ordinal"))
                inspected = true
                Messages.NO
            }) {
                interact { controls.openNative(request) }
            }
            assertTrue(inspected)
        }

    fun testStoryboardHandoffPreservesSdkCancellationInsteadOfReportingMissingTools() =
        withFrames { fixture ->
            val source = fixture.track().selection
            nativeExchange("mediaHandoff") {
                assertEquals(MediaHandoffSelection(source.source), decode<MediaHandoffSelection>(it))
                CompletableFuture.completedFuture(reply(null, phase = OperationPhase.CANCELLED))
            }
            assertEquals("Sarga operation cancelled.", failure { controls.storyboardHandoff(source) })
        }

    private fun preview(
        request: MediaRequest,
        value: MediaView,
    ) {
        nativeReply("preview", value) { assertEquals(request, decode<MediaRequest>(it)) }
    }

    private fun requestFor(
        track: IntellijStoryboardFrameSource,
        position: Long,
    ): MediaRequest =
        if (track.selection.source.format == "unreal.storyboard.media") {
            track.selection.copy(firstFrame = position, lastFrame = position)
        } else {
            track.selection.copy(savedFrame = SavedMediaFrame("beauty", "render-tool", position - clock.start, "main"))
        }

    private fun view(
        ref: ArtefactRef,
        image: ArtefactRef,
    ): MediaView =
        MediaView(ref, image.uri, "frame", capabilities, null, "24", emptyList(), emptyList(), preview = image)

    private fun handoff(
        expected: MediaHandoffSelection,
        plan: MediaHandoffPlan,
    ) {
        nativeReply("mediaHandoff", plan) { assertEquals(expected, decode<MediaHandoffSelection>(it)) }
    }

    private fun failure(action: suspend () -> Any?): String? =
        interact { runCatching { action() }.exceptionOrNull()?.message }

    private fun withFrames(exercise: (FrameFixture) -> Unit) {
        val root = Files.createTempDirectory("sarga-saved-frame-").toRealPath()
        try {
            exercise(FrameFixture(root))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private inner class FrameFixture(
        root: Path,
    ) {
        val bundle = Files.createDirectory(root.resolve("arrival-frame-bundle"))
        val member: Path = bundle.resolve("frame-8.png")
        val other: Path = root.resolve("unrelated.png")

        init {
            val png = BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB)
            png.setRGB(1, 1, 0xFF27C880.toInt())
            check(ImageIO.write(png, "png", member.toFile()))
            Files.copy(member, other)
        }

        val image =
            ArtefactRef(member.toUri(), imageFormat, storyboardFileDigest(member), target, null, null, "frame-8")

        fun track(format: String = "unreal.storyboard.media"): IntellijStoryboardFrameSource {
            val ref =
                ArtefactRef(bundle.toUri(), format, "frame-bundle-fingerprint", target, null, null, "arrival-frames")
            val chosen = MediaRequest(target, ref, "beauty", null, null, null, null, profile = "render-tool")
            return IntellijStoryboardFrameSource(chosen, clock, "main", null, null)
        }
    }
}
