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
import java.nio.file.StandardOpenOption.APPEND

class SdkStoryboardRecordsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var records: SdkStoryboardRecords
    private lateinit var rows: List<JsonNode>
    private lateinit var source: Path
    private lateinit var image: Path

    @BeforeEach
    fun loadRecordedArrival() {
        val project = root.toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("arrival", project.toUri(), 1),
                ":",
                "boards",
                "sarga",
                "graph",
                SourceDialect.KOTLIN,
            )
        records = SdkStoryboardRecords(SdkBuildScope(project, target), target)
        rows = resource("arrival-storyboard.json").use { sdkIdeJson.readTree(it).toList() }
        source = project.resolve("src/main/storyboards/route.json")
        image = project.resolve("src/main/resources/course.png")
        materialize("arrival-authored.json", source)
        materialize("arrival-preview.png", image)
    }

    @Test
    fun opensTheAuthoredArrivalSourceAndStillImageByTheirVerifiedIdentities() {
        val (header, panel) = rows
        val board = records.board(header, listOf(panel))
        val authored = checkNotNull(board.sdkIdentity)
        assertEquals("Arrival", board.title)
        assertEquals(source.toUri(), authored.source)
        assertEquals(artefactDigest(source), authored.sourceDigest)
        assertEquals("arrival", board.shots.single().id)
        val preview =
            board.shots
                .single()
                .media
                .single()
        assertEquals(image.toUri(), preview.uri)
        assertEquals("png", preview.format)
        assertEquals(artefactDigest(image), preview.identity)
        assertEquals(preview, board.thumbnail)
        assertTrue(board.groups.isEmpty())
        val gallery = records.board(header)
        assertTrue(gallery.shots.isEmpty())
        assertEquals(preview, gallery.thumbnail)
        assertTrue(gallery.outputs.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["omitted", "null", "unsupported"])
    fun keepsTheShotPreviewAvailableWithoutABoardThumbnail(description: String) {
        val (header, panel) = rows
        val board = header.deepCopy<ObjectNode>()
        when (description) {
            "omitted" -> board.remove("savedPreview")
            "null" -> board.putNull("savedPreview")
            else -> (board.required("savedPreview") as ObjectNode).put("type", "image/tiff")
        }

        assertNull(records.board(board).thumbnail)
        val opened = records.board(board, listOf(panel))
        assertNull(opened.thumbnail)
        val shot = opened.shots.single()
        val still = shot.media.single()
        assertEquals(image.toUri(), still.uri)
        assertEquals(artefactDigest(image), still.identity)
        assertTrue(opened.diagnostics.none { it.code == "storyboard.preview-unavailable" })
    }

    @Test
    fun keepsAuthoredPresentationFieldsSeparateFromSavedOutputs() {
        val (header, panel) = rows.map { it.deepCopy<ObjectNode>() }
        val authored = Files.newInputStream(source).use { sdkIdeJson.readTree(it) }
        val authoredPanel = authored.path("panels").first()
        val panelId = sdkIdeText(authoredPanel, "id")
        val description = sdkIdeText(authored.required("metadata"), "description")
        (header.required("declared") as ObjectNode).put("description", description)
        val declared = panel.required("declared") as ObjectNode
        declared.put("panelId", panelId)
        declared.set<JsonNode>("notes", authoredPanel.required("notes"))

        val board = records.board(header, listOf(panel))
        val shot = board.shots.single()
        assertEquals(description, board.description)
        assertEquals(panelId, shot.panelId)
        assertEquals("Hold on a lit cube.", shot.notes["action"])
        assertEquals("Fixed camera", shot.notes["camera"])
        assertTrue(board.outputs.isEmpty())
    }

    @Test
    fun omitsAChangedAuthoredSourceAndAChangedPinnedPreview() {
        val (header, panel) = rows
        val pinnedHeader = header.deepCopy<ObjectNode>()
        val pinned = panel.deepCopy<ObjectNode>()
        (pinnedHeader.required("savedPreview") as ObjectNode).put("sha256", artefactDigest(image))
        (pinned.required("savedPreview") as ObjectNode).put("sha256", artefactDigest(image))
        assertEquals(
            1,
            records
                .board(header, listOf(pinned))
                .shots
                .single()
                .media.size,
        )
        Files.writeString(source, "\n", APPEND)
        Files.writeString(image, "changed", APPEND)
        val changed = records.board(pinnedHeader, listOf(pinned))
        assertNull(changed.sdkIdentity?.source)
        assertNull(changed.thumbnail)
        assertTrue(
            changed.shots
                .single()
                .media
                .isEmpty(),
        )
        assertTrue(changed.diagnostics.any { it.code == "storyboard.preview-unavailable" })
    }

    @ParameterizedTest
    @ValueSource(strings = ["../storyboards/route.json", "/tmp/course.png", "aliased.png"])
    fun refusesToOpenAnUnsafePreviewPath(path: String) {
        val (header, panel) = rows
        val pinned = panel.deepCopy<ObjectNode>()
        (pinned.required("savedPreview") as ObjectNode).put("path", path)
        Files.createSymbolicLink(image.resolveSibling("aliased.png"), image)
        val board = records.board(header, listOf(pinned))
        assertTrue(
            board.shots
                .single()
                .media
                .isEmpty(),
        )
        assertTrue(board.diagnostics.any { it.code == "storyboard.preview-unavailable" })
    }

    @Test
    fun rejectsAnEntryFromAnotherRevisionOrRepeatedWithinTheBoard() {
        val (header, panel) = rows
        val oldPanel = panel.deepCopy<ObjectNode>().put("boardRevision", "0".repeat(64))
        val changed =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(header, listOf(oldPanel))
            }
        assertEquals("Sarga returned a different storyboard revision.", changed.message)
        val duplicate =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(header, listOf(panel, panel))
            }
        assertEquals("Sarga repeated a storyboard entry.", duplicate.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "1.5", "18446744073709551617", "true"])
    fun declinesAnInvalidPanelCountEvenWhenItCoercesToTheObservedLength(number: String) {
        val (header, panel) = rows
        val changed = header.deepCopy<ObjectNode>().set<ObjectNode>("childCount", sdkIdeJson.readTree(number))
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(changed, listOf(panel))
            }
        assertEquals("Sarga returned an incomplete storyboard panel order.", failure.message)
    }

    @Test
    fun rejectsTheRightBoardFromTheWrongTargetAndAnUnknownRootGroup() {
        val (header, panel) = rows
        val foreign = header.deepCopy<ObjectNode>()
        (foreign.required("source") as ObjectNode).put("targetId", ":other-boards")
        val wrongTarget =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(foreign, listOf(panel))
            }
        assertEquals("Sarga returned a storyboard from a different target.", wrongTarget.message)
        val missingGroup = header.deepCopy<ObjectNode>()
        missingGroup.putArray("orderedChildren").add("missing-group")
        val unknownGroup =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(missingGroup, listOf(panel))
            }
        assertEquals("Sarga returned inconsistent storyboard root groups.", unknownGroup.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["wrong kind", "foreign entry"])
    fun requiresTheActualBoardHeaderForTheRequestedArrivalRevision(dimension: String) {
        val (header, panel) = rows
        val changed = header.deepCopy<ObjectNode>()
        if (dimension == "wrong kind") changed.put("kind", "panel") else changed.put("entryId", "arrival")
        val problem =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(changed, listOf(panel))
            }
        assertEquals("Sarga did not return the requested storyboard header.", problem.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["unsupported media", "missing root", "foreign root", "null preview", "omitted preview"])
    fun keepsTheArrivalPanelReadableWhenItHasNoDirectlyOpenableStill(dimension: String) {
        val (header, panel) = rows
        val changed = panel.deepCopy<ObjectNode>()
        val preview = changed.required("savedPreview") as ObjectNode
        when (dimension) {
            "unsupported media" -> preview.put("type", "image/tiff")
            "missing root" -> preview.remove("root")
            "foreign root" -> preview.put("root", root.toRealPath().parent.toString())
            "null preview" -> changed.putNull("savedPreview")
            else -> changed.remove("savedPreview")
        }
        changed.put("title", " ")

        val view = records.board(header, listOf(changed))

        val shot = view.shots.single()
        assertEquals("arrival", shot.id)
        assertEquals("arrival", shot.title)
        assertTrue(shot.media.isEmpty())
        val advertisedPreview = dimension != "omitted preview"
        assertEquals(advertisedPreview, view.diagnostics.any { it.code == "storyboard.preview-unavailable" })
    }

    @ParameterizedTest
    @ValueSource(strings = ["omitted", "empty", "authored"])
    fun keepsTheNativeArrivalShotGroupsAndTheirOriginalReadingOrder(descriptionKind: String) {
        val rows = groupedArrival()
        val description = if (descriptionKind == "authored") "Alternate framing of the Arrival shot." else ""
        if (descriptionKind != "omitted") {
            val child = rows.single { sdkIdeText(it, "entryId") == "arrival-pickups" }
            (child.required("declared") as ObjectNode).put("description", description)
        }
        val board = records.board(rows.first(), rows.drop(1))

        assertEquals(listOf("arrival", "arrival-pickup"), board.shots.map { it.id })
        assertEquals(listOf(0, 1), board.shots.map { it.position })
        val primary = board.groups.single { it.id == "arrival-sequence" }
        val pickups = board.groups.single { it.id == "arrival-pickups" }
        assertEquals(listOf("arrival"), primary.entries)
        assertNull(primary.parent)
        assertEquals(primary.id, pickups.parent)
        assertEquals(listOf("arrival-pickup"), pickups.entries)
        assertEquals(description, pickups.description)
        assertEquals(source.toUri(), board.sdkIdentity?.source)
        assertEquals(artefactDigest(source), board.sdkIdentity?.sourceDigest)
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["root order", "missing nested member", "inverted member order", "detached child", "repeated board"],
    )
    fun declinesAnInconsistentSdkGroupHierarchyBeforeDisplayingArrival(reason: String) {
        val rows = groupedArrival()
        val header = rows.first()
        val primary = rows.single { sdkIdeText(it, "entryId") == "arrival-sequence" }
        val child = rows.single { sdkIdeText(it, "entryId") == "arrival-pickups" }
        var entries = rows.drop(1)
        when (reason) {
            "root order" -> header.putArray("orderedChildren").add("arrival-pickups")
            "missing nested member" -> primary.putArray("orderedChildren").add("arrival")
            "inverted member order" -> primary.putArray("orderedChildren").add("arrival").add("arrival-pickups")
            "detached child" -> (child.required("declared") as ObjectNode).put("parent", "another-sequence")
            else -> entries = entries + listOf(header)
        }

        val rejected =
            assertThrows(IllegalArgumentException::class.java) {
                records.board(header, entries)
            }

        val expected =
            when (reason) {
                "root order" -> "Sarga returned inconsistent storyboard root groups."
                "repeated board" -> "Sarga repeated a storyboard entry."
                else -> "Sarga returned inconsistent storyboard group members."
            }
        assertEquals(expected, rejected.message)
    }

    private fun groupedArrival(): List<ObjectNode> {
        val recorded = resource("arrival-grouped.json").use { sdkIdeJson.readTree(it) }
        Files.writeString(source, sdkIdeText(recorded, "source"))
        return recorded.items("items").map { it as ObjectNode }
    }

    private fun materialize(
        name: String,
        path: Path,
    ) {
        Files.createDirectories(path.parent)
        resource(name).use { Files.copy(it, path) }
    }

    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/sdk-batch/$name"))
}
