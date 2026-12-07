package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(120)
class UnrealAssetActionsLanguageServerIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_UNREAL_RECIPE_EVIDENCE", matches = ".+")
    fun bindsImportAndReimportChoicesToRealCourseReceipts() {
        val record = Path.of(checkNotNull(System.getenv("SARGA_LSP_UNREAL_RECIPE_EVIDENCE")))
        val evidence = JsonParser.parseString(Files.readString(record)).asJsonObject
        val root = Path.of(evidence.get("workspace").asString).toRealPath()
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val project = value(server.openProject(OpenProject(root.toUri())))
            val target = project.targets.single { it.ref.target == "course" }.ref
            val retained = receipts(server, target)
            val source = exactReceipt(retained, evidence.getAsJsonObject("source"))
            val prior = exactReceipt(retained, evidence.getAsJsonObject("prior"))
            val installedPackage = evidence.get("package").asString

            assertRecipe(server, source, source, null, "/Game/Props/Beacon")
            assertRecipe(server, prior, source, prior, installedPackage)

            val earlier = prior.copy(identity = "0".repeat(prior.identity.length))
            val rejected = await(server.asset(earlier))
            assertNull(rejected.value)
            val context = await(server.actionContext(assetSelection(earlier)))
            assertNull(context.value)
            assertEquals(rejected.diagnostics, context.diagnostics)
            assertEquals(retained.map { it.receiptId }.toSet(), receipts(server, target).map { it.receiptId }.toSet())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_STALE_UNREAL_RECIPE_EVIDENCE", matches = ".+")
    fun keepsRetainedCourseAssetsInspectableWhenTheirRecipesBelongToAnEarlierGraph() {
        val record = Path.of(checkNotNull(System.getenv("SARGA_LSP_STALE_UNREAL_RECIPE_EVIDENCE")))
        val evidence = JsonParser.parseString(Files.readString(record)).asJsonObject
        val root = Path.of(evidence.get("workspace").asString).toRealPath()
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val project = value(server.openProject(OpenProject(root.toUri())))
            val target = project.targets.single { it.ref.target == "course" }.ref
            val retained = receipts(server, target)

            for (recordName in listOf("source", "prior")) {
                val receipt = exactReceipt(retained, evidence.getAsJsonObject(recordName))
                val view = value(server.asset(receipt))
                assertEquals(receipt.receiptId, view.asset.receiptId)
                assertEquals(receipt.identity, view.asset.identity)
                assertTrue(view.recipes.isEmpty())
                assertTrue(view.diagnostics.any { it.code == "ASSET_RECIPE_STALE" })

                val menu = value(server.actionContext(assetSelection(receipt)))
                val inspect =
                    menu.actions
                        .single { it.id == "asset.inspect" }
                        .candidates
                        .single()
                assertEquals(view.asset, inspect.evidence?.ref)
                assertTrue(menu.actions.any { it.id == "asset.dependencies" })
                assertTrue(menu.actions.none { it.id in setOf("asset.import", "asset.reimport", "asset.convert") })
            }
        }
    }

    private fun assertRecipe(
        server: TestServer,
        selected: ArtefactRef,
        source: ArtefactRef,
        prior: ArtefactRef?,
        destination: String,
    ) {
        val operation = if (prior == null) "import" else "reimport"
        val asset = value(server.asset(selected))
        val recipe = asset.recipes.single { it.action == operation }
        val menu = value(server.actionContext(assetSelection(selected)))
        val action = menu.actions.single { it.id == "asset.$operation" }
        val choice = action.candidates.single { it.evidence?.assetRecipe == recipe }
        assertEquals(recipe.prerequisites.firstOrNull(), choice.diagnostic)
        assertEquals(asset.asset, choice.evidence?.ref)
        assertEquals(selected.target, choice.target)
        assertTrue(menu.actions.any { it.id == "asset.dependencies" })
        val native = checkNotNull(recipe.native)
        assertEquals(source.receiptId, native.source.receiptId)
        assertEquals(source.identity, native.source.digest)
        assertEquals(prior?.receiptId, native.prior?.receiptId)
        assertEquals(prior?.identity, native.prior?.digest)
        assertEquals(destination, native.packagePath)
    }

    private fun exactReceipt(
        receipts: List<ArtefactRef>,
        evidence: JsonObject,
    ): ArtefactRef {
        val ref = receipts.single { it.receiptId == evidence.get("receiptId").asString }
        assertEquals(evidence.get("digest").asString, ref.identity)
        return ref
    }

    private fun receipts(
        server: TestServer,
        target: TargetRef,
    ): List<ArtefactRef> {
        val query = ArtefactQuery(target, null, null, null, limit = 100)
        val page = value(server.artefacts(query))
        assertNull(page.next)
        return page.items.map { it.ref }
    }

    private fun assetSelection(ref: ArtefactRef): ActionContextSelection =
        ActionContextSelection(
            ActionContextSubject(evidence = ActionEvidenceSelection(asset = ref)),
            checkNotNull(ref.target).workspace,
        )

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(60, TimeUnit.SECONDS)

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        await(reply).let { checkNotNull(it.value) { it.diagnostics.joinToString { diagnostic -> diagnostic.message } } }
}
