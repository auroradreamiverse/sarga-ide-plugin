package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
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
        writeImage(root.resolve("product-26.png"), 8)
        assertEquals("asset.cursor", (saved.search(continuation) as Result.Failure).diagnostics.single().code)
    }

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
