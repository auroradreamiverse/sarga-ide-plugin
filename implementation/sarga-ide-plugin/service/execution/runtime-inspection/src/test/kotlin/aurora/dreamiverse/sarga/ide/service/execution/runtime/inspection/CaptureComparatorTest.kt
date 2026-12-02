package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO

class CaptureComparatorTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `compares two build receipts and real screenshot pixels captured at the same frame`() {
        val before = capture("first", Color.BLACK)
        val after = capture("second", Color.RED)
        val comparison = (CaptureComparator().compare(before, after) as Result.Success).value

        assertEquals(before.artefact, comparison.before)
        assertEquals(after.artefact, comparison.after)
        assertEquals("first → second", comparison.differences["build"])
        assertEquals("1 of 6", comparison.differences["image.changedPixels"])
        assertTrue(comparison.diagnostics.isEmpty())
    }

    @Test
    fun `reports changed settings and omits the pixel result when a recorded file was replaced`() {
        val comparator = CaptureComparator()
        val before = capture("first", Color.BLACK)
        val after = capture("second", Color.RED, mapOf("quality" to "preview")).copy(frame = 10)
        image(Path.of(after.artefact.uri), Color.BLUE)
        val comparison = (comparator.compare(before, after) as Result.Success).value

        assertEquals("final → preview", comparison.differences["settings.quality"])
        assertEquals("8 → 10", comparison.differences["frame"])
        assertFalse("image.changedPixels" in comparison.differences)
        assertEquals(setOf("inspection.conditions-differ", "inspection.image-evidence"), comparison.diagnostics.map { it.code }.toSet())
    }

    @Test
    fun `requires attributable captures of the same kind`() {
        val comparator = CaptureComparator()
        val first = capture("first", Color.BLACK)
        val second = capture("second", Color.RED)
        val kind = assertInstanceOf(Result.Failure::class.java, comparator.compare(first, second.copy(kind = "profile")))
        assertEquals("inspection.capture-kind", kind.diagnostics.single().code)
        val missing = assertInstanceOf(Result.Failure::class.java,
            comparator.compare(first, second.copy(artefact = second.artefact.copy(producer = null))))
        assertEquals("inspection.capture-evidence", missing.diagnostics.single().code)
    }

    private fun capture(buildId: String, pixel: Color, settings: Map<String, String> = mapOf("quality" to "final")): RuntimeCapture {
        val workspace = WorkspaceRef("arena", root.toUri(), 1)
        val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("$buildId.jar").toUri(), "jar", buildId, target, "build", null)
        val run = RunRef("run-$buildId", build, "local", "client", "123")
        val file = root.resolve("$buildId.png")
        image(file, pixel)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
        val fileRef = ArtefactRef(file.toUri(), "png", digest, target, "capture-$buildId", null)
        return RuntimeCapture(run, fileRef, "Arena", 8, "default", settings, "screenshot", "world", "camera")
    }

    private fun image(path: Path, pixel: Color) {
        val content = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)
        for (row in 0 until 2) for (column in 0 until 3) content.setRGB(column, row, Color.BLACK.rgb)
        content.setRGB(1, 0, pixel.rgb)
        assertTrue(ImageIO.write(content, "png", path.toFile()))
    }
}
