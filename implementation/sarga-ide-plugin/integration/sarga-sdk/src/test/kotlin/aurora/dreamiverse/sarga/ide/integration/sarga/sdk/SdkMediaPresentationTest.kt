package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkMediaPresentationTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkArrivalReplay
    private lateinit var presentation: SdkMediaPresentation

    @BeforeEach
    fun bindToTheRecordedArrivalFrame() {
        fixture = SdkArrivalReplay(root)
        val sdk = fixture.replay
        presentation = SdkMediaPresentation(sdk.scope, sdk.requests, SdkSavedReceipts(sdk.channel))
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @Test
    fun projectsNativeFrameEightAndRequestsItsBundleLocalOrdinalZero() {
        fixture.replay.respond(QUERY, fixture.page)
        fixture.replay.respond(FRAME, fixture.frameReply)
        fixture.replay.fail("capabilities.list", "OPERATION_UNAVAILABLE")
        val media = (preview() as Result.Success).value
        assertEquals(fixture.frame.toUri(), media.preview?.uri)
        assertEquals(artefactDigest(fixture.frame), media.preview?.identity)
        assertEquals(listOf(MediaRange("frames", 8, 9)), media.availableRanges)
        assertEquals("8–8 frames", media.metadata["availableRanges"])
        assertEquals("production", media.profile)
        assertEquals(setOf("openSaved"), media.capabilities.available)
        assertEquals(
            0L,
            fixture.replay
                .payload(1)
                .required("ordinal")
                .longValue(),
        )
        assertEquals(
            8L,
            fixture.replay
                .payload(0)
                .required("range")
                .required("start")
                .longValue(),
        )
        assertEquals(listOf("media.render"), fixture.replay.payload(2).strings("operationIds"))
    }

    @Test
    fun retainsPreferredProductAndRangeWhenTheSdkHasOnlyABundle() {
        fixture.replay.respond(QUERY, fixture.page)
        val view = fixture.current.copy(metadata = fixture.current.metadata - "workflowGraphRevision")
        val request = fixture.request.copy(firstFrame = null, lastFrame = null)
        val media = (presentation.preview(request, view, null) as Result.Success).value
        assertNull(media.preview)
        assertEquals(listOf(MediaRange("frames", 8, 9)), media.availableRanges)
        assertEquals(
            "The SDK returned a saved media bundle without an individual preview file.",
            media.diagnostics.single().message,
        )
        assertEquals(1L, fixture.replay.requestCount())
    }

    @Test
    fun resumesTheMediaCatalogueAndAvoidsChoosingAnAmbiguousProduct() {
        val first = fixture.page.deepCopy().put("nextCursor", "next-product")
        val second = fixture.page.deepCopy()
        (second.items("items").single() as ObjectNode).put("passId", "another-pass")
        fixture.replay.respond(QUERY, first)
        fixture.replay.respond(QUERY, second)
        fixture.replay.fail("capabilities.list", "OPERATION_UNAVAILABLE")
        val media = (preview() as Result.Success).value
        assertNull(media.preview)
        assertEquals("Select a render product and profile for this media source.", media.diagnostics.single().message)
        assertEquals("next-product", sdkIdeText(fixture.replay.payload(1), "cursor"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["passId", "profileId"])
    fun refusesASingleAvailableProductThatDiffersFromTheRequestedSelection(field: String) {
        val row = fixture.page.items("items").single() as ObjectNode
        row.put(field, "another-selection")
        fixture.replay.respond(QUERY, fixture.page)

        val failure = assertThrows(IllegalArgumentException::class.java) { preview() }

        assertEquals("Sarga returned a different media product or profile.", failure.message)
        assertEquals(1L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["replaced receipt", "unrelated receipt", "derived receipt"])
    fun requiresThePreviewReceiptToBelongToTheSelectedSource(relation: String) {
        val row = fixture.page.items("items").single() as ObjectNode
        val candidate = row.required("previewReceipt") as ObjectNode
        if (relation == "replaced receipt") {
            candidate.put("digest", "0".repeat(64))
        } else {
            candidate.put("receiptId", "derived-preview")
            val dependencies = candidate.putArray("dependencyReceiptIds")
            if (relation == "derived receipt") dependencies.add(checkNotNull(fixture.request.source.receiptId))
        }
        fixture.replay.respond(QUERY, fixture.page)
        if (relation == "derived receipt") {
            val pin = fixture.frameReply.required("bundle") as ObjectNode
            pin.put("receiptId", "derived-preview")
            fixture.replay.respond(FRAME, fixture.frameReply)
            fixture.replay.fail("capabilities.list", "OPERATION_UNAVAILABLE")

            val media = (preview() as Result.Success).value

            assertEquals(fixture.frame.toUri(), media.preview?.uri)
            assertEquals("derived-preview", sdkIdeText(fixture.replay.payload(1).required("bundle"), "receiptId"))
        } else {
            val failure = assertThrows(IllegalArgumentException::class.java) { preview() }

            assertEquals("Sarga returned a preview for a different media source.", failure.message)
            assertEquals(1L, fixture.replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["empty", "wrong revision", "repeated", "malformed cursor", "sdk page failure"])
    fun refusesIncompleteOrMismatchedMediaPages(dimension: String) {
        val first = fixture.page.deepCopy()
        val next = fixture.page.deepCopy()
        when (dimension) {
            "empty" -> first.putArray("items")
            "malformed cursor" -> first.put("nextCursor", 42)
            else -> first.put("nextCursor", "next")
        }
        fixture.replay.respond(QUERY, first)
        when (dimension) {
            "wrong revision" -> fixture.replay.respond(QUERY, next.put("revision", "other"))
            "repeated" -> fixture.replay.respond(QUERY, next.put("nextCursor", "next"))
            "sdk page failure" -> fixture.replay.fail(QUERY, "MEDIA_NOT_IN_RECEIPT")
        }
        if (dimension == "sdk page failure") {
            assertEquals("MEDIA_NOT_IN_RECEIPT", (preview() as Result.Failure).diagnostics.single().code)
        } else {
            assertThrows(IllegalArgumentException::class.java) { preview() }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "source id",
            "source digest",
            "source uri",
            "source format",
            "timebase unit",
            "retained range",
            "unavailable",
        ],
    )
    fun validatesTheSourceAndReportsAvailabilityBeforeOpeningAFrame(dimension: String) {
        val row = fixture.page.items("items").single() as ObjectNode
        val source = row.required("sourceReceipt") as ObjectNode
        when (dimension) {
            "source id" -> source.put("receiptId", "another")
            "source digest" -> source.put("digest", "0".repeat(64))
            "source uri" -> source.put("uri", root.resolve("other").toUri().toASCIIString())
            "source format" -> source.put("format", "other")
            "timebase unit" -> (row.required("timebase") as ObjectNode).put("unit", "ticks")
            "retained range" -> (row.required("previewReceipt").required("media") as ObjectNode).putArray("ranges")
            else -> row.put("availability", "stale")
        }
        fixture.replay.respond(QUERY, fixture.page)
        when (dimension) {
            "unavailable" -> {
                fixture.replay.fail("capabilities.list", "OPERATION_UNAVAILABLE")
                val media = (preview() as Result.Success).value
                assertNull(media.preview)
                assertEquals("The selected SDK preview is stale.", media.diagnostics.single().message)
            }

            "retained range" -> {
                assertThrows(IllegalStateException::class.java) { preview() }
            }

            else -> {
                assertThrows(IllegalArgumentException::class.java) { preview() }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "id",
            "digest",
            "passId",
            "profileId",
            "ordinal",
            "source frame",
            "timeline tick",
            "native frame",
            "clock",
            "product",
            "format",
            "bytes",
            "sdk failure",
        ],
    )
    fun refusesAFrameForADifferentSelectionOrChangedBytes(dimension: String) {
        val reply = fixture.frameReply
        val bundle = reply.required("bundle") as ObjectNode
        val position = reply.required("timelinePosition") as ObjectNode
        when (dimension) {
            "id" -> bundle.put("receiptId", "other")
            "digest" -> bundle.put("digest", "0".repeat(64))
            "passId", "profileId" -> reply.put(dimension, "foreign")
            "ordinal" -> reply.put("ordinal", 1)
            "source frame" -> reply.put("sourceFrame", 9)
            "timeline tick" -> position.put("tick", 7)
            "native frame" -> position.put("nativeFrame", 7)
            "clock" -> (position.required("clock") as ObjectNode).put("denominator", 30)
            "product" -> reply.put("productId", "beauty")
            "format" -> reply.put("format", "exr")
            "bytes" -> Files.writeString(fixture.frame, "changed")
        }
        fixture.replay.respond(QUERY, fixture.page)
        if (dimension == "sdk failure") {
            fixture.replay.fail(FRAME, "FRAME_NOT_RETAINED")
            assertEquals("FRAME_NOT_RETAINED", (preview() as Result.Failure).diagnostics.single().code)
        } else {
            fixture.replay.respond(FRAME, reply)
            val failure = assertThrows(IllegalArgumentException::class.java) { preview() }
            val message =
                if (dimension == "bytes") {
                    "The saved frame is unavailable or changed."
                } else {
                    "Sarga returned a different frame selection."
                }
            assertEquals(message, failure.message)
            assertTrue(fixture.replay.requestCount() <= 2L)
        }
    }

    @Test
    fun rejectsAnSdkFrameLocatorThatAliasesTheExactSavedPng() {
        val alias = Files.createSymbolicLink(fixture.frame.resolveSibling("linked-frame.png"), fixture.frame)
        val reply = fixture.frameReply
        (reply.required("content") as ObjectNode).put("uri", alias.toUri().toASCIIString())
        fixture.replay.respond(QUERY, fixture.page)
        fixture.replay.respond(FRAME, reply)

        val rejected = assertThrows(IllegalArgumentException::class.java) { preview() }
        assertEquals("The saved frame is unavailable or changed.", rejected.message)
        assertEquals(2L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(longs = [7L, 9L])
    fun refusesToOpenFramesOutsideTheRetainedArrivalInterval(frame: Long) {
        val request = fixture.request.copy(firstFrame = frame, lastFrame = frame)
        fixture.replay.respond(QUERY, fixture.page)

        val rejected =
            assertThrows(IllegalArgumentException::class.java) {
                presentation.preview(request, fixture.current, MediaRange("frames", frame, frame + 1))
            }

        assertEquals("Sarga did not report the requested frame in the retained Unreal range.", rejected.message)
        assertEquals(1L, fixture.replay.requestCount())
    }

    @Test
    fun rejectsAnSdkFrameLocatorOutsideTheRetainedArrivalBundle() {
        val adjacent = Files.copy(fixture.frame, root.resolve("another-shot.png"))
        val reply = fixture.frameReply
        (reply.required("content") as ObjectNode).put("uri", adjacent.toUri().toASCIIString())
        fixture.replay.respond(QUERY, fixture.page)
        fixture.replay.respond(FRAME, reply)

        val rejected = assertThrows(IllegalArgumentException::class.java) { preview() }

        assertEquals("The saved frame is unavailable or changed.", rejected.message)
        assertEquals(2L, fixture.replay.requestCount())
    }

    @Test
    fun refusesToOpenARetainedFrameThroughALinkedSubdirectory() {
        val nested = Files.createDirectory(fixture.frame.parent.resolve("frames"))
        val real = Files.copy(fixture.frame, nested.resolve("frame.png"))
        val alias = Files.createSymbolicLink(fixture.frame.parent.resolve("linked-frames"), nested)
        val reply = fixture.frameReply
        (reply.required("content") as ObjectNode).put("uri", alias.resolve(real.fileName).toUri().toASCIIString())
        fixture.replay.respond(QUERY, fixture.page)
        fixture.replay.respond(FRAME, reply)

        val rejected = assertThrows(IllegalArgumentException::class.java) { preview() }
        assertEquals("The saved frame is unavailable or changed.", rejected.message)
        assertEquals(2L, fixture.replay.requestCount())
    }

    @Test
    fun retainsVerifiedFramePlaybackAndTheSdkRenderPrerequisite() {
        val operation = "media.render"
        val revision = "arrival-catalogue"
        val capabilities = sdkIdeJson.createObjectNode().put("revision", revision)
        val row =
            capabilities
                .putArray("items")
                .addObject()
                .put("operationId", operation)
                .put("contractVersion", SDK_IDE_SCHEMA)
                .put("state", "missingPrerequisites")
        val scope = row.putObject("effectiveScope").put("revision", revision)
        fixture.replay.requests.exportScope.second
            .forEach { (key, value) -> scope.put(key, value) }
        row
            .putArray("prerequisites")
            .addObject()
            .put("code", "MEDIA_RENDER_TOOL_REQUIRED")
            .put("message", "Register the Unreal render tool for this target.")
        fixture.replay.respond(QUERY, fixture.page)
        fixture.replay.respond(FRAME, fixture.frameReply)
        fixture.replay.respond("capabilities.list", capabilities)

        val retained = (preview() as Result.Success).value

        assertEquals(fixture.frame.toUri(), retained.preview?.uri)
        assertEquals(setOf("openSaved"), retained.capabilities.available)
        assertEquals(
            "MEDIA_RENDER_TOOL_REQUIRED",
            retained.capabilities.unavailable
                .getValue(operation)
                .code,
        )
        assertTrue(retained.diagnostics.isEmpty())
    }

    @Test
    fun keepsTheAvailableTimelineWhenNoFrameBundleWasPublished() {
        val row = fixture.page.items("items").single() as ObjectNode
        row.putNull("previewReceipt")
        fixture.replay.respond(QUERY, fixture.page)
        val source = fixture.current.copy(metadata = fixture.current.metadata - "workflowGraphRevision")

        val retained = presentation.preview(fixture.request, source, MediaRange("frames", 8, 9)) as Result.Success

        assertNull(retained.value.preview)
        assertEquals(listOf(MediaRange("frames", 8, 9)), retained.value.availableRanges)
        assertEquals(
            "media.preview-unavailable",
            retained.value.diagnostics
                .single()
                .code,
        )
        assertEquals(1L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["passId", "profileId"])
    fun refusesToOpenAnExactFrameWithoutTheSdkProductSelection(field: String) {
        val row = fixture.page.items("items").single() as ObjectNode
        row.remove(field)
        val request =
            if (field == "passId") fixture.request.copy(variant = null) else fixture.request.copy(profile = null)
        fixture.replay.respond(QUERY, fixture.page)

        assertThrows(IllegalStateException::class.java) {
            presentation.preview(request, fixture.current, MediaRange("frames", 8, 9))
        }
        assertEquals(1L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["different timebase", "range selection"])
    fun neverOpensAnUnrealFrameByAnUnreviewedPosition(reason: String) {
        val row = fixture.page.items("items").single() as ObjectNode
        val current = fixture.current.copy(metadata = fixture.current.metadata - "workflowGraphRevision")
        if (reason == "different timebase") {
            val retained =
                row
                    .required("previewReceipt")
                    .required("media")
                    .items("ranges")
                    .single() as ObjectNode
            retained.put("unit", "ticks")
        }
        fixture.replay.respond(QUERY, fixture.page)

        if (reason == "different timebase") {
            val rejected =
                assertThrows(IllegalArgumentException::class.java) {
                    presentation.preview(fixture.request, current, MediaRange("frames", 8, 9))
                }
            assertEquals("Sarga did not report the requested frame in the retained Unreal range.", rejected.message)
        } else {
            val request = fixture.request.copy(lastFrame = 9)
            val presented = presentation.preview(request, current, MediaRange("frames", 8, 10)) as Result.Success
            assertNull(presented.value.preview)
            assertEquals(listOf(MediaRange("frames", 8, 9)), presented.value.availableRanges)
        }
        assertEquals(1L, fixture.replay.requestCount())
    }

    private fun preview(): Result<MediaView> =
        presentation.preview(fixture.request, fixture.current, MediaRange("frames", 8, 9))

    private companion object {
        const val QUERY = "media.query"
        const val FRAME = "media.frames.open"
    }
}
