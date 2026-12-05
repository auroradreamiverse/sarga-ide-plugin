package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
class SdkNativeMediaPreviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var frame: Path
    private lateinit var receipt: ObjectNode
    private lateinit var catalogue: ObjectNode
    private lateinit var capability: ObjectNode
    private lateinit var request: MediaRequest

    @BeforeEach
    fun prepareTheRetainedCourseRuntimeFrame() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-course-preview")
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        frame = copyNativePreview("course-frame.png", project)
        receipt = nativePreviewReply("course-frame-receipt.json")
        catalogue = nativePreviewReply("course-frame-media.json")
        capability = nativePreviewReply("course-frame-capability.json")
        val uri = frame.toUri().toASCIIString()
        for (opened in listOf(receipt, capability)) {
            opened.put("contentUri", uri)
            (opened.required("receipt") as ObjectNode).put("uri", uri)
        }
        val item = catalogue.items("items").single() as ObjectNode
        (item.required("sourceReceipt") as ObjectNode).put("uri", uri)
        val source =
            SdkReceiptRecord(receipt.required("receipt"), replay.scope, "current")
                .summary(replay.target, emptyList())
        assertEquals(source.ref.identity, artefactDigest(frame))
        request = MediaRequest(replay.target, source.ref, null, null, null, null, null)
    }

    @AfterEach
    fun closeWorkspaceSession() = replay.close()

    @Test
    fun opensTheOriginalSavedPngUsingTheSdkProjectionWithoutRequiringARenderProduct() {
        val row = catalogue.items("items").single() as ObjectNode
        row.putNull("previewReceipt").putNull("timebase")
        respondToSelection()
        replay.respond("receipts.open", capability)

        val result = (SdkMedia(replay.channel).preview(request) as Result.Success).value

        assertEquals(request.source, result.preview)
        assertEquals(frame.toUri(), result.resource)
        assertEquals(emptyList<String>(), result.diagnostics.map { it.code })
        assertEquals(request.source.receiptId, sdkIdeText(replay.payload(2), "receiptId"))
        assertEquals(request.source.identity, sdkIdeText(replay.payload(2), "expectedDigest"))
        assertEquals("previewCapabilities", sdkIdeText(replay.payload(2).required("projection"), "kind"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["different source", "unavailable", "missing", "sdk failure", "changed bytes"])
    fun withholdsTheOriginalFrameWhenItsCapabilityOrBytesDoNotMatch(reason: String) {
        val projection = capability.required("projection") as ObjectNode
        val item = projection.items("items").single() as ObjectNode
        when (reason) {
            "different source" -> item.put("sourceReceiptId", "different-runtime-capture")
            "unavailable" -> item.put("availability", "unavailable")
            "missing" -> projection.putArray("items")
            "changed bytes" -> Files.writeString(frame, "The retained output has been replaced.")
        }
        respondToSelection()
        if (reason == "sdk failure") {
            replay.fail("receipts.open", "RECEIPT_PROJECTION_INVALID")
        } else {
            replay.respond("receipts.open", capability)
        }

        val result = (SdkMedia(replay.channel).preview(request) as Result.Success).value

        assertNull(result.preview)
        assertEquals("media.preview-unavailable", result.diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun checksBytesBeforeProjectingAnAvailableFileReceipt(unchanged: Boolean) {
        val row = catalogue.items("items").single() as ObjectNode
        row.put("availability", "available")
        row.set<ObjectNode>("previewReceipt", receipt.required("receipt"))
        if (!unchanged) Files.writeString(frame, "The retained output has been replaced.")
        respondToSelection()
        replay.respond("receipts.open", receipt)
        if (!unchanged) replay.respond("receipts.open", capability)

        val result = (SdkMedia(replay.channel).preview(request) as Result.Success).value

        assertEquals(request.source.takeIf { unchanged }, result.preview)
        assertEquals(if (unchanged) 3L else 4L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["explicit pass", "explicit profile", "replaced preview", "deleted original"])
    fun doesNotUseTheExternalProjectionToBypassTheSelectedPreview(reason: String) {
        val row = catalogue.items("items").single() as ObjectNode
        val media = SdkMedia(replay.channel)
        var selection = request
        when (reason) {
            "explicit pass" -> {
                row.put("passId", "main")
                selection = request.copy(variant = "main")
            }

            "explicit profile" -> {
                row.put("profileId", "production")
                selection = request.copy(profile = "production")
            }

            "replaced preview" -> {
                row.put("availability", "available")
                row.set<ObjectNode>("previewReceipt", receipt.required("receipt"))
            }

            "deleted original" -> {
                row.putNull("previewReceipt")
            }
        }
        respondToSelection()
        if (reason == "replaced preview") {
            replay.fail("receipts.open", "RECEIPT_REPLACED")
            replay.fail("receipts.open", "RECEIPT_PROJECTION_INVALID")
        }

        if (reason == "deleted original") Files.delete(frame)
        val result = media.preview(selection)

        if (reason == "deleted original") {
            assertEquals("sdk.media", (result as Result.Failure).diagnostics.single().code)
            assertEquals(1L, replay.requestCount())
        } else {
            assertNull((result as Result.Success).value.preview)
            assertEquals(if (reason == "replaced preview") 4L else 2L, replay.requestCount())
        }
    }

    private fun respondToSelection() {
        replay.respond("receipts.open", receipt)
        replay.respond("media.query", catalogue)
    }
}

internal fun nativePreviewReply(name: String): ObjectNode =
    checkNotNull(SdkNativeMediaPreviewTest::class.java.getResourceAsStream("/sdk-native-previews/$name"))
        .use { sdkIdeJson.readTree(it).required("result") as ObjectNode }

internal fun copyNativePreview(
    name: String,
    directory: Path,
): Path {
    val path = directory.resolve(name)
    checkNotNull(SdkNativeMediaPreviewTest::class.java.getResourceAsStream("/sdk-native-previews/$name"))
        .use { Files.copy(it, path) }
    return path
}
