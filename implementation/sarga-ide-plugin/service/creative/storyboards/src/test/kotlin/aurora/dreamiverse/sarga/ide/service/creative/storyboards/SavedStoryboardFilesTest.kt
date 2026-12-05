package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE

class SavedStoryboardFilesTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsSavedDeclarationsAndTheirMediaInsideTheWorkspace() {
        val workspace = Files.createDirectory(root.resolve("workspace")).toRealPath()
        val boards = Files.createDirectory(workspace.resolve("boards"))
        val file = Files.writeString(boards.resolve("harbour.json"), """{"id":"harbour"}""")
        val outside = Files.writeString(root.resolve("external.json"), """{"id":"other"}""")
        val alias = Files.createSymbolicLink(boards.resolve("linked.json"), outside)
        val files = SavedStoryboardFiles(workspace)
        assertEquals(file, files.resolve(workspace, "boards/harbour.json"))
        for (invalid in listOf("../external.json", outside.toString())) {
            assertThrows(IllegalArgumentException::class.java) { files.resolve(workspace, invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { files.inside(alias) }
        assertThrows(IllegalArgumentException::class.java) { files.fingerprint(boards) }
        assertThrows(IllegalArgumentException::class.java) { files.read(boards, "JSON") }
    }

    @Test
    fun verifiesExactJsonAndYamlBytesAndRejectsUnsupportedDeclarations() {
        val workspace = root.toRealPath()
        val json = Files.writeString(workspace.resolve("harbour.json"), """{"id":"harbour","title":"Arrival"}""")
        val yaml = Files.writeString(workspace.resolve("harbour.yaml"), "id: harbour\ntitle: Arrival\n")
        val files = SavedStoryboardFiles(workspace)
        val (left, leftDigest) = files.read(json, "JSON")
        val (right, rightDigest) = files.read(yaml, "YAML")
        assertEquals(left, right)
        assertEquals(files.fingerprint(json), leftDigest)
        assertEquals(files.fingerprint(yaml), rightDigest)
        assertTrue(leftDigest != rightDigest)
        assertThrows(IllegalArgumentException::class.java) { files.read(yaml, "XML") }

        Files.writeString(json, "[]")
        assertThrows(IllegalArgumentException::class.java) { files.read(json, "JSON") }
    }

    @Test
    fun limitsAStoryboardDeclarationBeforeParsingIt() {
        val workspace = root.toRealPath()
        val file = Files.createFile(workspace.resolve("large-board.json"))
        val limit = 4L * 1024 * 1024
        Files.newByteChannel(file, WRITE).use { channel ->
            channel.position(limit)
            channel.write(ByteBuffer.wrap(byteArrayOf(0)))
        }
        val files = SavedStoryboardFiles(workspace)
        val failure = assertThrows(IllegalArgumentException::class.java) { files.read(file, "JSON") }
        assertTrue(failure.message.orEmpty().contains("exceeds the read limit"))
    }
}
