package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class SdkEditorDocumentTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun mapsAnAuthoredCourseNameAcrossUtf16AndMixedLineEndings() {
        val uri = root.resolve("Course.sarga").toUri()
        val authored = "package example\r\nval course = \"⛳🚩\"\rval checkpoint = \"Green\"\n"
        val snapshot = snapshot(uri, authored)
        val document = SdkEditorDocument(snapshot)
        val start = authored.indexOf("🚩")
        val selection = Range(start, start + "🚩".length)
        val wire = sdkIdeJson.valueToTree<ObjectNode>(document.wireRange(selection))
        assertEquals(1, wire.path("start").path("line").intValue())
        assertEquals(2, wire.path("end").path("character").intValue() - wire.path("start").path("character").intValue())
        val emoji = wire.path("start").path("character").intValue()
        assertEquals(selection.start, document.point(1, emoji)?.range?.start)
        assertNull(document.point(1, emoji + 1))
        assertEquals(selection.end, document.point(1, emoji + 2)?.range?.start)
        val roundtrip = document.span(wire)
        assertEquals(selection, roundtrip.range)
        assertEquals(7L, roundtrip.revision)
        assertNull(roundtrip.contentDigest)
        assertEquals(authored.indexOf("val checkpoint"), document.point(2, 0)?.range?.start)
        assertEquals(authored.length, document.point(3, 0)?.range?.start)
        assertNull(document.point(3, 1))
        assertNull(document.point(-1, 0))
        assertEquals(authored, document.payload()["text"])
    }

    @Test
    fun rejectsCoordinatesForAnotherDocumentAnotherRevisionOrInsideCrLf() {
        val uri = root.resolve("Course.sarga").toUri()
        val authored = "package example\r\nval course = \"Beacon\""
        val document = SdkEditorDocument(snapshot(uri, authored))
        val wire = sdkIdeJson.valueToTree<ObjectNode>(document.wireRange(Range(0, 7)))
        assertTrue(document.owns(wire))
        val foreign = wire.deepCopy().put("uri", root.resolve("Other.sarga").toUri().toString())
        assertFalse(document.owns(foreign))
        for (record in listOf(foreign, wire.deepCopy().put("revision", "6"))) {
            assertThrows(IllegalArgumentException::class.java) { document.span(record) }
        }
        val pastEnd = Range(authored.length + 1, authored.length + 1)
        assertThrows(IllegalArgumentException::class.java) { document.wireRange(pastEnd) }
        val lineEnding = authored.indexOf('\n')
        val invalid =
            assertThrows(IllegalArgumentException::class.java) {
                document.wireRange(Range(lineEnding, lineEnding))
            }
        assertEquals("Choose a source position outside a line ending.", invalid.message)
        for ((line, column) in listOf(-1 to 0, 0 to -1, 1 to 1000, 3 to 0)) {
            val altered = wire.deepCopy()
            (altered.required("end") as ObjectNode).put("line", line).put("character", column)
            assertThrows(IllegalArgumentException::class.java) { document.span(altered) }
        }
        val coerced = wire.deepCopy()
        (coerced.required("end") as ObjectNode).set<JsonNode>("line", sdkIdeJson.readTree("\"0\""))
        assertThrows(IllegalArgumentException::class.java) { document.span(coerced) }
    }

    @Test
    fun retainsSavedCourseContentIdentityAndRejectsChangedOrExternalSource() {
        val project = Files.createDirectory(root.resolve("project")).toRealPath()
        val source = Files.writeString(project.resolve("Course.sarga"), "package example\nval course = \"Beacon\"\n")
        val digest = artefactDigest(source)
        val saved = SdkEditorDocument.readSaved(project, source.toUri(), digest)
        val position = checkNotNull(saved.point(1, 4))
        assertNull(position.revision)
        assertEquals(digest, position.contentDigest)
        assertEquals(position, saved.span(sdkIdeJson.valueToTree(saved.wireRange(position.range))))
        assertEquals(digest, SdkEditorDocument.readSaved(project, source.toUri(), null).payload()["revision"])
        Files.writeString(source, "package example\nval course = \"Changed\"\n")
        val changed =
            assertThrows(IllegalArgumentException::class.java) {
                SdkEditorDocument.readSaved(project, source.toUri(), digest)
            }
        assertEquals("The saved location changed after Sarga resolved it.", changed.message)
        val outside = Files.writeString(root.resolve("Outside.sarga"), "package outside\n")
        val alias = Files.createSymbolicLink(project.resolve("Linked.sarga"), outside)
        for (file in listOf(project, outside, alias)) {
            assertThrows(
                IllegalArgumentException::class.java,
            ) { SdkEditorDocument.readSaved(project, file.toUri(), null) }
        }
        for (uri in listOf(URI("https://example.test/Course.sarga"), URI("file://host/Course.sarga"))) {
            assertThrows(IllegalArgumentException::class.java) { SdkEditorDocument.readSaved(project, uri, null) }
        }
    }

    private fun snapshot(
        uri: URI,
        text: String,
    ): SourceSnapshot {
        val target =
            TargetRef(WorkspaceRef("course", root.toUri(), 1), ":", "course", "sarga", "graph", SourceDialect.KOTLIN)
        return SourceSnapshot(target, uri, 7, text)
    }
}
