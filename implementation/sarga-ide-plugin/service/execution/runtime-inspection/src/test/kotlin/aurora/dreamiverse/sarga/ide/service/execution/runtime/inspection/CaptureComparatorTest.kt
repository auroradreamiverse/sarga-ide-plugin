package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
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
import java.net.URI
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

    @Test
    fun comparesNativeRolesAndMissingSettingsWithoutMixingImagesIntoTraceEvidence() {
        val baseline = capture("first", Color.BLACK)
        val before = baseline.copy(kind = "trace", world = null, scene = null, observationSequence = null)
        val second = capture("second", Color.RED)
        val native = SdkRuntimeBinding(second.run.build.identity, "preview-device", "server")
        val after =
            second.copy(
                kind = "trace",
                world = "Arena",
                scene = "Collision",
                observationSequence = 11L,
                run = second.run.copy(nativeBinding = native),
                settings = mapOf("exposure" to "low"),
            )
        val comparator = CaptureComparator()
        val comparison = (comparator.compare(before, after) as Result.Success).value
        assertEquals("local → preview-device", comparison.differences["destination"])
        assertEquals("client → server", comparison.differences["role"])
        assertEquals("unreported → Arena", comparison.differences["world"])
        assertEquals("unreported → 11", comparison.differences["observation"])
        assertEquals("final → unreported", comparison.differences["settings.quality"])
        assertEquals("unreported → low", comparison.differences["settings.exposure"])
        assertFalse(comparison.differences.keys.any { it.startsWith("image.") })
        assertEquals("inspection.conditions-differ", comparison.diagnostics.single().code)
    }

    @Test
    fun comparesImageDimensionsAndRequiresAnExactReadableLocalReceipt() {
        val before = capture("first", Color.BLACK)
        val second = capture("second", Color.RED).copy(kind = "unreal-frame")
        val file = Path.of(second.artefact.uri)
        val resized = BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB)
        assertTrue(ImageIO.write(resized, "png", file.toFile()))
        val after = second.copy(artefact = second.artefact.copy(identity = digest(file)))
        val reference = before.copy(kind = after.kind)
        val comparator = CaptureComparator()
        val resizedReport = (comparator.compare(reference, after) as Result.Success).value
        assertEquals("3 × 2 → 3 × 5", resizedReport.differences["image.dimensions"])

        assertTrue(ImageIO.write(BufferedImage(5, 2, BufferedImage.TYPE_INT_ARGB), "png", file.toFile()))
        val changedWidth = after.copy(artefact = after.artefact.copy(identity = digest(file)))
        val widthReport = (comparator.compare(reference, changedWidth) as Result.Success).value
        assertEquals("3 × 2 → 5 × 2", widthReport.differences["image.dimensions"])

        Files.writeString(file, "retained metadata, without its expected PNG")
        val invalidImage = after.artefact.copy(identity = digest(file))
        val unavailable = after.artefact.copy(uri = root.resolve("missing.png").toUri())
        val remote = after.artefact.copy(uri = URI.create("https://example.invalid/arena.png"))
        val badDigest = after.artefact.copy(identity = "unverified")
        for (invalid in listOf(unavailable, invalidImage, remote, badDigest)) {
            val result = (comparator.compare(reference, after.copy(artefact = invalid)) as Result.Success).value
            assertEquals("inspection.image-evidence", result.diagnostics.single().code)
            assertFalse(result.differences.keys.any { it.startsWith("image.") })
        }
        val metadataOnly = after.copy(artefact = invalidImage.copy(format = "sarga-runtime-trace"))
        val result = (comparator.compare(reference, metadataOnly) as Result.Success).value
        assertTrue(result.diagnostics.isEmpty())
        assertEquals("png → sarga-runtime-trace", result.differences["format"])
    }

    @Test
    fun rejectsCapturesWithoutAnExactBuildAndOutputOwner() {
        val capture = capture("first", Color.BLACK)
        val run = capture.run
        val artefact = capture.artefact
        val invalid =
            listOf(
                capture.copy(run = run.copy(id = "")),
                capture.copy(run = run.copy(role = "")),
                capture.copy(run = run.copy(processId = "")),
                capture.copy(run = run.copy(destinationId = "")),
                capture.copy(run = run.copy(build = run.build.copy(target = null))),
                capture.copy(run = run.copy(build = run.build.copy(identity = ""))),
                capture.copy(run = run.copy(build = run.build.copy(uri = URI.create("course.jar")))),
                capture.copy(kind = ""),
                capture.copy(profile = ""),
                capture.copy(frame = -1),
                capture.copy(observationSequence = -1L),
                capture.copy(artefact = artefact.copy(target = null)),
                capture.copy(artefact = artefact.copy(uri = URI.create("arena.png"))),
                capture.copy(artefact = artefact.copy(identity = "")),
                capture.copy(artefact = artefact.copy(format = "")),
            )
        val comparator = CaptureComparator()
        for (evidence in invalid) {
            val result = comparator.compare(capture, evidence)
            val diagnostic = assertInstanceOf(Result.Failure::class.java, result).diagnostics.single()
            assertEquals("inspection.capture-evidence", diagnostic.code)
        }
        assertInstanceOf(Result.Failure::class.java, comparator.compare(invalid.first(), capture))
    }

    private fun capture(buildId: String, pixel: Color, settings: Map<String, String> = mapOf("quality" to "final")): RuntimeCapture {
        val workspace = WorkspaceRef("arena", root.toUri(), 1)
        val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("$buildId.jar").toUri(), "jar", buildId, target, "build", null)
        val run = RunRef("run-$buildId", build, "local", "client", "123")
        val file = root.resolve("$buildId.png")
        image(file, pixel)
        val fileRef = ArtefactRef(file.toUri(), "png", digest(file), target, "capture-$buildId", null)
        return RuntimeCapture(run, fileRef, "Arena", 8, "default", settings, "screenshot", "world", "camera")
    }

    private fun image(path: Path, pixel: Color) {
        val content = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)
        for (row in 0 until 2) for (column in 0 until 3) content.setRGB(column, row, Color.BLACK.rgb)
        content.setRGB(1, 0, pixel.rgb)
        assertTrue(ImageIO.write(content, "png", path.toFile()))
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
}
