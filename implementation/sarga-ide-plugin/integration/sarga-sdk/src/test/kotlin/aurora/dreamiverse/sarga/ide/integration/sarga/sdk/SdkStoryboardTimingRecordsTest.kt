package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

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
import java.time.Duration

class SdkStoryboardTimingRecordsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var records: SdkStoryboardRecords
    private lateinit var header: ObjectNode
    private lateinit var panels: List<ObjectNode>
    private lateinit var authored: Path

    @BeforeEach
    fun loadTheAuthoredHarbourReview() {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("harbour", project.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", "sarga", "graph", SourceDialect.KOTLIN)
        records = SdkStoryboardRecords(SdkBuildScope(project, target), target)
        val rows = sdkPipelineFixture("harbour-storyboard.json").items("items").map { it as ObjectNode }
        header = rows.first()
        panels = rows.drop(1)
        val source = header.required("source")
        authored = project.resolve(sdkIdeText(source, "path"))
        Files.createDirectories(authored.parent)
        checkNotNull(javaClass.getResourceAsStream("/sdk-pipeline-replies/harbour-production.sarga"))
            .use { Files.copy(it, authored) }
    }

    @Test
    fun retainsHarbourPanelOrderDeclaredTimingAndTheExactVoiceCueSource() {
        val board = records.board(header, panels)
        assertEquals(authored.toUri(), board.sdkIdentity?.source)
        val timing = checkNotNull(board.timing)
        assertEquals("review-playback", timing.selection.profileId)
        assertEquals(board.revision, timing.selection.boardRevision)
        assertEquals(artefactDigest(authored), timing.selection.sourceDigest)
        assertEquals(listOf("arrival", "reaction", "return"), board.shots.map { it.id })
        assertEquals(listOf(0, 1, 2), board.shots.map { it.position })
        val arrival = board.shots.first()
        assertEquals(Duration.ofSeconds(10), arrival.start)
        assertEquals(Duration.ofSeconds(1), arrival.length)
        val reaction = board.shots[1]
        assertEquals(Duration.ofSeconds(11), reaction.start)
        assertTrue(reaction.cues.single().contains("\"id\":\"voice\""))
        assertTrue(reaction.cueTiming.single().contains("\"cueId\":\"voice\""))
    }

    @ParameterizedTest
    @ValueSource(strings = ["boardId", "boardRevision", "profileDigest", "sourceDigest", "timelineDigest"])
    fun refusesTimingForADifferentBoardRevisionOrSource(field: String) {
        val timing = header.required("timingSelection") as ObjectNode
        (header.required("declared") as ObjectNode).put("timelineDigest", sdkIdeText(timing, "timelineDigest"))
        timing.put(field, "different")
        val problem = assertThrows(IllegalArgumentException::class.java) { records.board(header, panels) }
        assertEquals("Sarga advertised timing for a different storyboard source or profile.", problem.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["source", "profile"])
    fun retainsNativeTimingPinsWhenAnOlderHeaderOmitsOneDuplicatePin(missing: String) {
        val selection = header.required("timingSelection")
        val authoredPin = sdkIdeText(selection, "sourceDigest")
        val profilePin = sdkIdeText(selection, "profileDigest")
        if (missing == "source") {
            (header.required("source") as ObjectNode).remove("digest")
        } else {
            (header.required("declared") as ObjectNode).remove("profileDigest")
        }

        val board = records.board(header, panels)
        val timing = checkNotNull(board.timing).selection

        assertEquals(authoredPin, timing.sourceDigest)
        assertEquals(profilePin, timing.profileDigest)
        if (missing == "source") assertNull(board.sdkIdentity?.source)
        if (missing == "profile") assertNull(board.sdkIdentity?.profileDigest)
    }

    @ParameterizedTest
    @ValueSource(strings = ["negative", "zero denominator", "malformed numerator"])
    fun rejectsAnInvalidRationalPanelOffset(dimension: String) {
        val first =
            panels
                .first()
                .required(
                    "declared",
                ).required("range")
                .required("start")
                .required("offset") as ObjectNode
        when (dimension) {
            "negative" -> first.put("numerator", "-1")
            "zero denominator" -> first.put("denominator", "0")
            else -> first.put("numerator", "invalid")
        }
        assertThrows(IllegalArgumentException::class.java) { records.board(header, panels) }
    }

    @Test
    fun retainsTheDeclaredHoldWhenOnlyOneRangeBoundaryIsAvailable() {
        val first = panels.first().required("declared") as ObjectNode
        (first.required("range") as ObjectNode).remove("end")
        val cueOffset =
            panels[1]
                .required("declared")
                .items("cues")
                .single()
                .required("placement")
                .required("offset")
        (first.required("hold") as ObjectNode).set<JsonNode>("value", cueOffset)
        val panel = records.board(header, panels).shots.first()
        assertEquals(Duration.ofSeconds(10), panel.start)
        assertEquals(Duration.ofMillis(250), panel.length)
    }

    @Test
    fun retainsTheSourceDigestWhenTheAuthoredBoardBytesHaveChanged() {
        val digest = sdkIdeText(header.required("source"), "digest")
        Files.writeString(authored, "changed")
        val board = records.board(header, panels)
        assertNull(board.sdkIdentity?.source)
        assertEquals(digest, board.sdkIdentity?.sourceDigest)
        assertEquals(digest, board.timing?.selection?.sourceDigest)
    }
}
