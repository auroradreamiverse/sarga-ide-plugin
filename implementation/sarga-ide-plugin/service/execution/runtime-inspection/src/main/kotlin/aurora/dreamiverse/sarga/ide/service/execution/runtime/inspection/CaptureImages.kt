package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO

/** Compares locally recorded image evidence using the exact bytes named by its receipt. */
internal class CaptureImages {
    fun canCompare(before: RuntimeCapture, after: RuntimeCapture): Boolean =
        before.kind in imageKinds &&
            listOf(before.artefact, after.artefact).all { it.format.lowercase() in imageFormats }

    fun compare(before: ArtefactRef, after: ArtefactRef): Result<Map<String, String>> = try {
        val left = read(before)
        val right = read(after)
        val size = "${left.width} × ${left.height}"
        if (left.width != right.width || left.height != right.height) {
            Result.success(mapOf("image.dimensions" to "$size → ${right.width} × ${right.height}"))
        } else {
            var changed = 0L
            val leftRow = IntArray(left.width)
            val rightRow = IntArray(left.width)
            for (row in 0 until left.height) {
                left.getRGB(0, row, left.width, 1, leftRow, 0, left.width)
                right.getRGB(0, row, right.width, 1, rightRow, 0, right.width)
                changed += leftRow.indices.count { column -> leftRow[column] != rightRow[column] }
            }
            Result.success(mapOf("image.changedPixels" to "$changed of ${left.width.toLong() * left.height}"))
        }
    } catch (failure: Exception) {
        Result.Failure(listOf(inspectionDiagnostic(
            "inspection.image-evidence", failure.message ?: "Image evidence could not be verified.", "warning",
        )))
    }

    private fun read(artefact: ArtefactRef): BufferedImage {
        require(artefact.uri.scheme == "file" && artefact.identity.matches(sha256)) {
            "Pixel comparison needs a local image with a SHA-256 receipt."
        }
        val path = Path.of(artefact.uri)
        require(Files.isRegularFile(path)) { "The recorded image file is unavailable." }
        val bytes = Files.readAllBytes(path)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        require(digest == artefact.identity) { "A recorded image differs from its capture receipt." }
        return ImageIO.read(ByteArrayInputStream(bytes)) ?: error("The recorded image format could not be decoded.")
    }

    private companion object {
        val imageKinds = setOf("screenshot", "unreal-frame")
        val imageFormats = setOf("png", "jpeg", "jpg", "sarga-unreal-frame")
        val sha256 = Regex("[0-9a-f]{64}")
    }
}
