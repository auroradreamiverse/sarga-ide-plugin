package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

internal object SavedAssetImages {
    data class Preview(val files: List<ArtefactRef>, val metadata: Map<String, String>, val diagnostics: List<Diagnostic>)

    fun read(file: Path, ref: ArtefactRef): Preview {
        val expected = when (ref.format.lowercase()) {
            "png" -> "png"
            "jpg", "jpeg" -> "jpeg"
            "gif" -> "gif"
            else -> return unavailable("A native preview for ${ref.format} requires a preview receipt from Sarga.")
        }
        return try {
            Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                MemoryCacheImageInputStream(input).use { stream ->
                    val reader = ImageIO.getImageReaders(stream).asSequence()
                        .firstOrNull { it.formatName.equals(expected, ignoreCase = true) }
                        ?: return unavailable("The saved image does not match its format.")
                    try {
                        reader.setInput(stream, true, true)
                        val width = reader.getWidth(0)
                        val height = reader.getHeight(0)
                        val pixels = width.toLong() * height
                        if (width <= 0 || height <= 0 || pixels > MAX_PIXELS) {
                            unavailable("The saved image exceeds the preview dimension limit.")
                        } else {
                            Preview(listOf(ref), mapOf("width" to width.toString(), "height" to height.toString()), emptyList())
                        }
                    } finally {
                        reader.dispose()
                    }
                }
            }
        } catch (_: IOException) {
            unavailable("The saved image header could not be read.")
        }
    }

    private fun unavailable(message: String): Preview = Preview(
        emptyList(), emptyMap(), listOf(assetDiagnostic("asset.preview-unavailable", message, "info")),
    )

    private const val MAX_PIXELS = 40_000_000L
}
