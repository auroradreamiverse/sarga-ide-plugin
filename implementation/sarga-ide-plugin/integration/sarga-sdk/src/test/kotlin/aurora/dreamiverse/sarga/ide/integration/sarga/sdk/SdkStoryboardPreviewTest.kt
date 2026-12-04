package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SdkStoryboardPreviewTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun bindsTheSameSavedReceiptFromTheBoardAndItsOriginatingEntry() {
        val project = root.toRealPath()
        val target = TargetRef(WorkspaceRef("fixture", project.toUri(), 1), ":", "main", "sdk", "graph", SourceDialect.KOTLIN)
        val records = SdkStoryboardRecords(SdkBuildScope(project, target), target)
        val uri = project.resolve("out.png").toUri()
        val source = project.resolve("board.yaml").toUri()
        val pin = "f".repeat(64)
        val json = ObjectMapper()
        val receipt = """{"receiptId":"saved","operationId":"work","targetId":":main","format":"png","formatVersion":1,
            "uri":"$uri","digest":"$pin","sourceRefs":["$source"],"dependencyReceiptIds":[],
            "board":{"boardId":"board","boardRevision":"current","shotId":"intro"}}"""
        val preview = """{"content":{"kind":"receipt","receipt":{"receiptId":"saved","uri":"$uri","digest":"$pin","format":"png"}},
            "boardId":"board","boardRevision":"current","entryId":"intro","shotId":"intro","sourceRefs":["$source"],
            "effectiveSettings":{"scale":"2"},"profileId":"preview","profileRevision":"profile-revision",
            "timeline":{"timebase":{"timelineId":"edit","unit":"ticks","numerator":1,"denominator":24},
                "ranges":[{"unit":"ticks","start":4,"endExclusive":10}]},"actionRevision":"review","operationId":"work",
            "availability":"replaced"}"""
        fun row(kind: String, entry: String, details: String) = json.readTree("""
            {"kind":"$kind","boardId":"board","boardRevision":"current","entryId":"$entry","title":"Entry",
             "boardType":"storyboard","subject":"fixture","source":{"kind":"authored","targetId":":main"},
             "childCount":1,"orderedChildren":[],"declared":{},"mediaReceipts":[$receipt],"savedPreviews":[$details]}
        """.trimIndent())
        val header = row("board", "board", preview)
        val view = records.board(header, listOf(row("panel", "intro", preview)))
        val saved = view.savedPreviews.single()
        assertEquals(saved, view.shots.single().savedPreviews.single())
        assertEquals("saved", saved.content.receiptId)
        assertEquals("replaced", saved.availability)
        assertEquals("2", saved.effectiveSettings["scale"])
        assertEquals(4L, saved.ranges.single().start)
        assertThrows(IllegalArgumentException::class.java) {
            records.board(header, listOf(row("panel", "intro", preview.replace("intro", "other"))))
        }
    }
}
