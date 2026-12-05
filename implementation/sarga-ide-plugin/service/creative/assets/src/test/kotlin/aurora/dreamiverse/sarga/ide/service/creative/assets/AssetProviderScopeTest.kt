package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path

class AssetProviderScopeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsOnlyCatalogueResultsFromTheSelectedTargetAndUsage() {
        val view = view()
        val asset = view.asset
        val target = checkNotNull(asset.target)
        val scene =
            asset.copy(
                uri = root.resolve("courtyard.blend").toUri(),
                format = "blend",
                identity = "courtyard-scene",
            )
        val query = AssetQuery(target, "  copper  ", " png ", scene, null, graphUsage = "  courtyard  ")
        val accepted = view.copy(usedBy = listOf(scene))
        val page = Page(listOf(accepted), "next-page", "catalogue-v1")
        val provider = BoundaryResponses(Result.Success(page))
        assertEquals(Result.Success(page), AssetService(provider).search(query))
        assertEquals(query.copy(text = "copper", kind = "png", graphUsage = "courtyard"), provider.lastQuery)

        val invalids =
            listOf(
                page.copy(revision = ""),
                page.copy(items = listOf(accepted.copy(asset = asset.copy(target = target.copy(target = "preview"))))),
                page.copy(items = listOf(view)),
            )
        for (invalid in invalids) {
            val search = AssetService(BoundaryResponses(Result.Success(invalid))).search(query)
            assertEquals("asset.scope", errorCode(search))
        }
    }

    @Test
    fun refusesInspectionRepliesForAnotherAssetOrOutOfScopePreview() {
        val view = view()
        val asset = view.asset
        val target = checkNotNull(asset.target)
        val foreign = target.copy(workspace = target.workspace.copy(revision = 2L))
        val old = view.copy(asset = asset.copy(identity = "old-texture"))
        val changed = view.copy(previews = listOf(asset.copy(target = foreign)))
        for (result in listOf(old, changed)) {
            val inspection = AssetService(BoundaryResponses(inspection = Result.Success(result))).inspect(asset)
            assertEquals("asset.identity", errorCode(inspection))
        }
        val failed = Result.Failure(emptyList())
        val inspection = AssetService(BoundaryResponses(inspection = failed)).inspect(asset)
        assertEquals(failed, inspection)
    }

    @Test
    fun acceptsAnApprovedAbsoluteNativeEditorLocationAndDeclinesAnUnboundOne() {
        val asset = view().asset
        val target = checkNotNull(asset.target)
        val approval = ActionGrant(target.workspace, "asset.open-native", true, target.graphFingerprint, "approved")
        val local = Result.Success(root.resolve("Courtyard.uproject").toUri())
        val accepted = AssetService(BoundaryResponses(handoff = local)).openNative(asset, approval)
        assertEquals(local, accepted)
        val relative = Result.Success(URI.create("Courtyard.uproject"))
        val rejected = AssetService(BoundaryResponses(handoff = relative)).openNative(asset, approval)
        assertEquals("asset.handoff", errorCode(rejected))
    }

    private fun view(): AssetView {
        val workspace = WorkspaceRef("course-materials", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "textures", "sarga", "course-graph", SourceDialect.KOTLIN)
        val asset = ArtefactRef(root.resolve("copper.png").toUri(), "png", "saved-copper", target, "image-import", null)
        return AssetView(asset, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    // The real SDK filters these contradictory replies before returning them.
    private class BoundaryResponses(
        private val page: Result<Page<AssetView>> = Result.Failure(emptyList()),
        private val inspection: Result<AssetView> = Result.Failure(emptyList()),
        private val handoff: Result<Uri> = Result.Failure(emptyList()),
    ) : SdkAssetAccess {
        var lastQuery: AssetQuery? = null
            private set

        override fun search(query: AssetQuery): Result<Page<AssetView>> {
            lastQuery = query
            return page
        }

        override fun inspect(asset: ArtefactRef): Result<AssetView> = inspection

        override fun convert(request: AssetConversion): Operation<AssetView> = error("No conversion was requested.")

        override fun openNative(
            asset: ArtefactRef,
            grant: ActionGrant,
        ): Result<Uri> = handoff
    }
}
