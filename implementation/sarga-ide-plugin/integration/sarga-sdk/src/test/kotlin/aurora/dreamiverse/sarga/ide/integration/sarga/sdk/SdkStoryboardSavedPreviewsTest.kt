package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkStoryboardSavedPreviewsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var records: SdkStoryboardRecords
    private lateinit var header: ObjectNode
    private lateinit var panel: ObjectNode

    @BeforeEach
    fun loadTheRetainedNativeArrivalReceipts() {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("arrival", project.toUri(), 1)
        val target = TargetRef(workspace, ":", "boards", "sarga", "graph", SourceDialect.KOTLIN)
        records = SdkStoryboardRecords(SdkBuildScope(project, target), target)
        val rows = sdkPipelineFixture("arrival-preview-records.json")
        header = rows[0] as ObjectNode
        panel = rows[1] as ObjectNode
    }

    @Test
    fun keepsCutsceneAndAnimaticReceiptsAttachedToTheSameAuthoredShot() {
        val board = records.board(header, listOf(panel))
        val arrival = board.shots.single()
        assertEquals("arrival", arrival.id)
        assertEquals(setOf("preview", "production"), arrival.savedPreviews.map { it.profileId }.toSet())
        assertEquals(
            2,
            arrival.savedPreviews
                .map { it.content.receiptId }
                .toSet()
                .size,
        )
        assertEquals(setOf("unreal.storyboard.media"), arrival.media.map { it.format }.toSet())
        assertEquals(arrival.media.map { it.receiptId }.toSet(), board.outputs.map { it.receiptId }.toSet())
        assertTrue(arrival.savedPreviews.all { it.shotId == "arrival" && it.boardRevision == board.revision })
        assertTrue(arrival.savedPreviews.all { it.ranges == listOf(MediaRange("frames", 8, 9)) })
    }

    @Test
    fun showsTheEvidenceForAnUnavailablePreviewWithoutOfferingItsMedia() {
        val rejected = panel.items("savedPreviews").first() as ObjectNode
        val id = sdkIdeText(rejected.required("content").required("receipt"), "receiptId")
        rejected.put("availability", "removed")
        val arrival = records.board(header, listOf(panel)).shots.single()
        assertEquals("removed", arrival.savedPreviews.single { it.content.receiptId == id }.availability)
        assertTrue(arrival.media.none { it.receiptId == id })
        assertEquals(1, arrival.media.size)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "boardId",
            "boardRevision",
            "entryId",
            "shotId",
            "operationId",
            "uri",
            "receiptId",
            "digest",
            "format",
        ],
    )
    fun refusesAPreviewThatCannotBeProvenFromTheAttachedReceipt(dimension: String) {
        val preview = panel.items("savedPreviews").first() as ObjectNode
        if (dimension in setOf("uri", "receiptId", "digest", "format")) {
            val linked = preview.required("content").required("receipt") as ObjectNode
            linked.put(dimension, if (dimension == "uri") "file:///course-arrival/other/" else "other")
        } else {
            preview.put(dimension, "foreign")
        }
        val error = assertThrows(IllegalArgumentException::class.java) { records.board(header, listOf(panel)) }
        val expected =
            if (dimension in setOf("boardId", "boardRevision", "entryId", "shotId")) {
                "Sarga returned a saved preview for a different storyboard entry."
            } else {
                "Sarga returned a preview that differs from its attached receipt."
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["boardId", "boardRevision", "shotId"])
    fun refusesAnAttachedReceiptForAnotherStoryboardOrShot(field: String) {
        val next = panel.items("mediaReceipts").first().required("board") as ObjectNode
        next.put(field, "foreign")
        val error = assertThrows(IllegalArgumentException::class.java) { records.board(header, listOf(panel)) }
        val expected =
            if (field == "shotId") {
                "Sarga attached media from a different shot."
            } else {
                "Sarga attached media from a different storyboard."
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["current", "changed bytes", "missing bytes"])
    fun showsDirectPreviewContentOnlyWhenTheSavedPngMatches(dimension: String) {
        val preview = panel.items("savedPreviews").first() as ObjectNode
        val file = root.toRealPath().resolve("arrival.png")
        val stream = checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/arrival-frame.png"))
        stream.use { Files.copy(it, file) }
        val digest = artefactDigest(file)
        when (dimension) {
            "changed bytes" -> Files.writeString(file, "changed")
            "missing bytes" -> Files.delete(file)
        }
        preview
            .putObject(
                "content",
            ).put("kind", "content")
            .put("uri", file.toUri().toASCIIString())
            .put("digest", digest)
        preview.remove("timeline")
        panel.putArray("mediaReceipts")
        panel.putArray("savedPreviews").add(preview)
        val observed = records.board(header, listOf(panel)).shots.single()
        val retained = observed.savedPreviews.single().content
        assertEquals(digest, retained.digest)
        assertNull(retained.receiptId)
        if (dimension == "current") {
            assertEquals(file.toUri(), observed.media.single().uri)
            assertEquals("png", observed.media.single().format)
        } else {
            assertTrue(observed.media.isEmpty())
        }
    }
}
