package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import java.util.zip.CRC32
import javax.imageio.ImageIO

class SavedAssetCatalogueTest {
    @TempDir
    lateinit var root: Path

    private val saved = SavedAssetCatalogue()

    @Test
    fun `compares saved raster revisions and reports a stale receipt`() {
        val file = root.resolve("product-key.png")
        writeImage(file, 8)
        val query = query()
        val before = success(saved.search(query)).items.single()
        assertEquals("8", before.metadata["width"])
        assertEquals(listOf(before.asset), before.previews)
        assertEquals(before, success(saved.inspect(before.asset, query.target)))

        writeImage(file, 16)
        val after = success(saved.search(query)).items.single()
        assertNotEquals(before.asset.identity, after.asset.identity)
        val difference = success(AssetComparison().compare(before, after))
        assertEquals("8 → 16", difference.differences["asset.width"])
        assertEquals("asset.changed", (saved.inspect(before.asset, query.target) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun `continues the same asset selection and rejects an inventory change`() {
        repeat(26) { index -> writeImage(root.resolve("product-${index.toString().padStart(2, '0')}.png"), 8) }
        Files.writeString(root.resolve("readme.txt"), "Storyboard source notes")
        val query = query()
        val first = success(saved.search(query))
        assertEquals(25, first.items.size)
        val continuation = query.copy(cursor = checkNotNull(first.next))
        val last = success(saved.search(continuation))
        assertEquals("product-25.png", Path.of(last.items.single().asset.uri).fileName.toString())
        assertNull(last.next)
        for (invalid in listOf("${first.revision}/0", "${first.revision}/1", "${first.revision}/100", "different/25")) {
            assertEquals("asset.cursor", failure(saved.search(query.copy(cursor = invalid))))
        }
        writeImage(root.resolve("product-26.png"), 8)
        assertEquals("asset.cursor", (saved.search(continuation) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun keepsSearchAndInspectionWithinTheSelectedSavedFiles() {
        val directory = Files.createDirectory(root.resolve("assets"))
        val image = directory.resolve("Product-wood.PNG")
        val outside = Files.createDirectory(root.resolve("other"))
        writeImage(image, 8)
        val text = Files.writeString(directory.resolve("product-wood.txt"), "Wood texture notes")
        val selection = query().copy(locations = listOf(directory.toUri(), image.toUri()), text = "WOOD", kind = "PNG")
        val found = success(saved.search(selection)).items.single()
        assertEquals(image.toRealPath().toUri(), found.asset.uri)
        assertEquals("png", found.metadata["format"])
        assertEquals(found, success(saved.search(selection.copy(text = null))).items.single())
        assertTrue(success(saved.search(selection.copy(kind = "gif"))).items.isEmpty())
        assertTrue(success(saved.search(selection.copy(text = "missing"))).items.isEmpty())
        val invalidCursor = selection.copy(cursor = "unrelated/not-a-page")
        assertEquals("asset.cursor", failure(saved.search(invalidCursor)))
        val foreign =
            selection.copy(
                target = selection.target.copy(workspace = selection.target.workspace.copy(root = outside.toUri())),
            )
        assertEquals("asset.location", failure(saved.search(foreign)))
        val remote = selection.copy(locations = listOf(URI.create("https://example.invalid/wood.png")))
        assertEquals("asset.location", failure(saved.search(remote)))
        val missing = selection.copy(locations = listOf(root.resolve("missing.png").toUri()))
        assertEquals("asset.read", failure(saved.search(missing)))
        assertEquals("asset.format", failure(saved.inspect(found.asset.copy(format = "gif"), selection.target)))
        assertEquals("asset.format", failure(saved.inspect(found.asset.copy(uri = text.toUri()), selection.target)))
        assertEquals(
            "asset.format",
            failure(saved.inspect(found.asset.copy(uri = directory.toUri()), selection.target)),
        )
    }

    @Test
    fun preparesRasterPreviewsAndLeavesUnsupportedOrMismatchedFilesAsMetadata() {
        val gif = root.resolve("product-turntable.gif")
        val jpeg = root.resolve("product-light.jpg")
        val mismatched = root.resolve("product-mismatch.png")
        val native = Files.writeString(root.resolve("product-native.obj"), "o Cube\nv 0 0 0\n")
        assertTrue(ImageIO.write(BufferedImage(5, 6, BufferedImage.TYPE_INT_RGB), "gif", gif.toFile()))
        assertTrue(ImageIO.write(BufferedImage(4, 6, BufferedImage.TYPE_INT_RGB), "jpeg", jpeg.toFile()))
        Files.copy(gif, mismatched)
        val assets =
            success(saved.search(query().copy(kind = null))).items.associateBy {
                Path.of(it.asset.uri).fileName.toString()
            }
        assertEquals("5", assets.getValue(gif.fileName.toString()).metadata["width"])
        assertEquals("4", assets.getValue(jpeg.fileName.toString()).metadata["width"])
        for (path in listOf(mismatched, native)) {
            val asset = assets.getValue(path.fileName.toString())
            assertTrue(asset.previews.isEmpty())
            assertEquals("asset.preview-unavailable", asset.diagnostics.last().code)
        }

        val located = assets.getValue(jpeg.fileName.toString())
        Files.delete(jpeg)
        val unreadable = SavedAssetImages.read(jpeg, located.asset)
        assertTrue(unreadable.files.isEmpty())
        assertEquals("The saved image header could not be read.", unreadable.diagnostics.single().message)
    }

    @Test
    fun declinesAnOversizedPngPreviewFromItsHeaderWithoutDecodingPixels() {
        val file = root.resolve("product-large.png")
        writePngHeader(file)
        val asset = success(saved.search(query())).items.single()
        assertTrue(asset.previews.isEmpty())
        assertEquals("The saved image exceeds the preview dimension limit.", asset.diagnostics.last().message)
    }

    private fun writePngHeader(file: Path) {
        val header = ByteArrayOutputStream()
        val hex = HexFormat.of()
        val width = 10_000
        val height = 5_000
        DataOutputStream(header).use { data ->
            data.writeBytes("IHDR")
            data.writeInt(width)
            data.writeInt(height)
            data.write(hex.parseHex("0802000000")) // 8-bit RGB with standard filtering and no interlace.
        }
        val chunk = header.toByteArray()
        val checksum = CRC32().also { it.update(chunk) }
        DataOutputStream(Files.newOutputStream(file)).use { data ->
            data.write(hex.parseHex("89504e470d0a1a0a"))
            data.writeInt(chunk.size - 4)
            data.write(chunk)
            data.writeInt(checksum.value.toInt())
        }
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun query(): AssetQuery {
        val target = TargetRef(WorkspaceRef("catalogue", root.toUri(), 1), ":", "visuals", "sarga", "graph", SourceDialect.KOTLIN)
        return AssetQuery(target, "product", "png", null, null, listOf(root.toUri()))
    }

    private fun writeImage(file: Path, width: Int) {
        assertTrue(ImageIO.write(BufferedImage(width, 10, BufferedImage.TYPE_INT_ARGB), "png", file.toFile()))
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
