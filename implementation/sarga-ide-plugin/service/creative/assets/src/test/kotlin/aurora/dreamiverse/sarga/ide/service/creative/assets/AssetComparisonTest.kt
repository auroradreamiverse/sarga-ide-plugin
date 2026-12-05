package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetProvenance
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetReceiptLink
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path

class AssetComparisonTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reportsRealReceiptLineageAndSettingsWithoutClaimingPixelComparison() {
        val source = source()
        val original = AssetView(source, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val copper = source.copy(identity = "copper-variant", producer = "texture-import")
        val link = AssetReceiptLink("texture-original", source.identity, "current")
        val lineage =
            AssetProvenance(listOf(source.uri), listOf("CourseMaterial"), listOf(link), emptyList(), true, true)
        val imported =
            original.copy(
                asset = copper,
                dependencies = listOf(source),
                provenance = lineage,
                settings = mapOf("colorSpace" to "sRGB"),
            )
        val comparison = AssetComparison()
        val changes = (comparison.compare(original, imported) as Result.Success).value
        assertEquals("unreported → sRGB", changes.differences["settings.colorSpace"])
        assertEquals("unreported → texture-import", changes.differences["producer"])
        assertTrue("asset.inputReceipts" in changes.differences)
        assertTrue("asset.sources" in changes.differences)
        assertEquals("asset.metadata-comparison", changes.diagnostics.single().code)

        val regenerated =
            imported.copy(
                provenance = lineage.copy(derivedVariants = listOf(link.copy(receiptId = "texture-preview"))),
            )
        val recorded = (comparison.compare(imported, regenerated) as Result.Success).value
        assertEquals(setOf("asset.derivedReceipts"), recorded.differences.keys)
        val unbound = (comparison.compare(imported, original) as Result.Success).value
        assertEquals("sRGB → unreported", unbound.differences["settings.colorSpace"])
    }

    @Test
    fun rejectsForeignOrUnidentifiedAssetDependenciesAndPreviews() {
        val source = source()
        val view = AssetView(source, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val target = checkNotNull(source.target)
        val external = target.copy(workspace = target.workspace.copy(revision = 2L))
        val badAssets =
            listOf(
                view.copy(asset = source.copy(target = null)),
                view.copy(asset = source.copy(uri = URI.create("materials/wood.png"))),
                view.copy(asset = source.copy(identity = "")),
                view.copy(asset = source.copy(format = "")),
                view.copy(dependencies = listOf(source.copy(target = external))),
                view.copy(previews = listOf(source.copy(identity = ""))),
            )
        val comparison = AssetComparison()
        for (invalid in badAssets) {
            reject(comparison.compare(view, invalid))
        }
        reject(comparison.compare(badAssets.first(), view))
        reject(comparison.compare(badAssets.last(), view))
        val sameWorkspace = view.copy(usedBy = listOf(source.copy(target = target.copy(module = ":lighting"))))
        assertInstanceOf(Result.Success::class.java, comparison.compare(view, sameWorkspace))
    }

    private fun reject(result: Result<*>) {
        val failure = assertInstanceOf(Result.Failure::class.java, result)
        assertEquals("asset.comparison-selection", failure.diagnostics.single().code)
    }

    private fun source(): ArtefactRef {
        val workspace = WorkspaceRef("course-materials", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "lights", "sarga", "course-graph", SourceDialect.KOTLIN)
        return ArtefactRef(root.resolve("copper.png").toUri(), "png", "source-copper", target, null, null)
    }
}
