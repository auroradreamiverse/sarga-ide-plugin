package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkAssetInventoryTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var assets: SdkAssets
    private lateinit var inspected: ObjectNode
    private lateinit var catalogued: ObjectNode
    private lateinit var selected: ArtefactRef
    private lateinit var savedFile: Path
    private lateinit var declarations: Path

    @BeforeEach
    fun selectTheInstalledSdkBeaconReceipt() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-beacon-inventory")
        declarations =
            Files.writeString(
                replay.scope.root.resolve("sarga.project.json"),
                """{"targets":[{"id":":course"}]}""",
            )
        savedFile = replay.scope.root.resolve("Beacon.glb")
        checkNotNull(javaClass.getResourceAsStream("/sdk-asset-replies/Beacon.glb")).use { Files.copy(it, savedFile) }
        assets = SdkAssets(replay.channel)
        inspected = sdkAssetFixture("beacon-inspect.json") as ObjectNode
        catalogued = sdkAssetFixture("beacon-search.json") as ObjectNode
        val row = inspected.required("receipt") as ObjectNode
        row.put("uri", savedFile.toUri().toASCIIString())
        (inspected.items("previewChoices").single() as ObjectNode).put("uri", savedFile.toUri().toASCIIString())
        selected = SdkAssetRecords(replay.scope, replay.target).asset(inspected).asset
        assertEquals(artefactDigest(savedFile), selected.identity)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun returnsBeaconAndItsDerivedUnrealVariantsWithTheirReceiptLineage() {
        replay.respond("assets.search", catalogued)
        val rows = value(assets.search(query())).items
        val source = rows.first { it.metadata["name"] == "Beacon.glb" }
        val derived = rows.first { it.metadata["name"] == "Beacon-reimported.unreal-content" }
        assertEquals(selected.receiptId, source.asset.receiptId)
        assertEquals(selected.identity, source.asset.identity)
        val sourceFacts = checkNotNull(source.provenance)
        val derivedFacts = checkNotNull(derived.provenance)
        assertEquals(listOf(":course-artefacts"), sourceFacts.graphUsages)
        assertFalse(sourceFacts.derivedVariantsComplete)
        assertTrue(sourceFacts.derivedVariants.isEmpty())
        replay.respond("assets.inspect", inspected)
        replay.respond("assets.recipes.list", sdkAssetFixture("beacon-recipes.list.json"))
        val inspectedFacts = checkNotNull(value(assets.inspect(selected)).provenance)
        val relationship = inspectedFacts.derivedVariants.single { it.receiptId == derived.asset.receiptId }
        assertEquals(derived.asset.identity, relationship.digest)
        assertEquals("current", relationship.availability)
        val input = derivedFacts.dependencies.single { it.receiptId == selected.receiptId }
        assertEquals("unavailable", input.availability)
        assertNull(input.digest)
        assertTrue(source.previews.isEmpty())
    }

    @Test
    fun forwardsNativeSearchFiltersAndKeepsTheSdkContinuation() {
        val records = catalogued.items("items")
        catalogued.putArray("items").add(records.first())
        catalogued.put("nextCursor", "after-beacon")
        replay.respond("assets.search", catalogued)
        val search =
            query().copy(
                text = "Beacon.glb",
                kind = selected.format,
                graphUsage = ":course-artefacts",
                operationId = selected.nativeOperationId,
                version = 1,
                profileId = "review-profile",
                producerId = "orchestration.installed",
                cursor = "requested-page",
            )
        val page = value(assets.search(search))
        assertEquals("after-beacon", page.next)
        assertEquals(
            selected.receiptId,
            page.items
                .single()
                .asset.receiptId,
        )
        val payload = replay.payload(0)
        assertEquals(
            sdkIdeJson.valueToTree<JsonNode>(
                mapOf(
                    "name" to search.text,
                    "nativeType" to search.kind,
                    "graphUsage" to search.graphUsage,
                    "operationId" to search.operationId,
                    "version" to search.version,
                    "toolProfileId" to search.profileId,
                    "producerId" to search.producerId,
                    "cursor" to search.cursor,
                ),
            ),
            payload,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["cursor", "id", "revision", "source", "dependency flag", "variant flag"])
    fun refusesAnInconsistentAssetInventoryInsteadOfPresentingUnverifiedRows(dimension: String) {
        val first = catalogued.items("items").first() as ObjectNode
        when (dimension) {
            "cursor" -> catalogued.put("nextCursor", 17)
            "id" -> first.put("assetId", "unrelated")
            "revision" -> first.put("assetRevision", "unrelated")
            "source" -> first.putArray("source").add("file:///another/Beacon.sarga")
            "dependency flag" -> first.put("dependencyCatalogueAvailable", "true")
            "variant flag" -> first.put("derivedVariantsComplete", "true")
        }
        replay.respond("assets.search", catalogued)
        assertEquals("sdk.asset", failure(assets.search(query())))
    }

    @ParameterizedTest
    @ValueSource(strings = ["outside project", "selected output usage", "SDK rejection"])
    fun keepsUnsupportedSelectionsAndSdkDiscoveryDenialsDistinct(case: String) {
        val request =
            when (case) {
                "outside project" -> {
                    Files.delete(declarations)
                    query()
                }

                "selected output usage" -> {
                    query().copy(usedBy = selected)
                }

                else -> {
                    replay.fail("assets.search", "ASSET_CATALOGUE_UNAVAILABLE")
                    query()
                }
            }
        val expected = if (case == "SDK rejection") "ASSET_CATALOGUE_UNAVAILABLE" else "sdk.unsupported"
        assertEquals(expected, failure(assets.search(request)))
        assertEquals(if (case == "SDK rejection") 1L else 0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["current", "removed", "recipe denial", "inspect denial"])
    fun inspectsTheExactBeaconRevisionAndLooksUpRecipesOnlyWhenItIsCurrent(state: String) {
        if (state == "inspect denial") {
            replay.fail("assets.inspect", "ASSET_STALE")
            assertEquals("ASSET_STALE", failure(assets.inspect(selected)))
            assertEquals(1L, replay.requestCount())
            return
        }
        if (state == "removed") inspected.put("availability", state)
        replay.respond("assets.inspect", inspected)
        when (state) {
            "current" -> replay.respond("assets.recipes.list", sdkAssetFixture("beacon-recipes.list.json"))
            "recipe denial" -> replay.fail("assets.recipes.list", "ASSET_RECIPES_UNAVAILABLE")
        }
        val result = value(assets.inspect(selected))
        assertEquals(selected, result.asset)
        assertTrue(result.recipes.isEmpty())
        assertTrue(result.previews.isEmpty())
        assertEquals(if (state == "removed") "removed" else "current", result.metadata["availability"])
        assertEquals(if (state == "removed") 1L else 2L, replay.requestCount())
        assertEquals(selected.receiptId, sdkIdeText(replay.payload(0), "assetId"))
        assertEquals(selected.identity, sdkIdeText(replay.payload(0), "assetRevision"))
        assertEquals(state == "recipe denial", result.diagnostics.any { it.code == "ASSET_RECIPES_UNAVAILABLE" })
    }

    @Test
    fun declinesNativeOpenBeforeGettingAnEditorUnlessTheExactAssetIsApproved() {
        val grant =
            ActionGrant(
                replay.target.workspace,
                "asset.open-native",
                false,
                replay.target.graphFingerprint,
                "review-beacon",
            )
        assertEquals("asset.unapproved", failure(assets.openNative(selected, grant)))
        assertEquals("sdk.unsupported", failure(assets.openNative(selected.copy(receiptId = null), grant)))
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun preservesTheConfiguredEditorDenialAfterVerifyingTheSavedFile() {
        val grant =
            ActionGrant(
                replay.target.workspace,
                "asset.open-native",
                true,
                replay.target.graphFingerprint,
                "review-beacon",
            )
        val opened = sdkAssetFixture("beacon-receipt.json") as ObjectNode
        opened.put("contentUri", savedFile.toUri().toASCIIString())
        (opened.required("receipt") as ObjectNode).put("uri", savedFile.toUri().toASCIIString())
        replay.respond("receipts.open", opened)
        replay.fail("assets.editor.open", "ASSET_EDITOR_UNSUPPORTED")
        assertEquals("ASSET_EDITOR_UNSUPPORTED", failure(assets.openNative(selected, grant)))
        assertEquals(selected.receiptId, sdkIdeText(replay.payload(1), "receiptId"))
        assertEquals(selected.identity, sdkIdeText(replay.payload(1), "expectedDigest"))
        assertEquals("unreal-editor", sdkIdeText(replay.payload(1), "toolProfileId"))
        assertFalse(replay.payload(1).required("review").isEmpty)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "current", "removed", "different preview", "missing", "linked directory", "non-file",
            "different preview kind", "missing preview URI", "external raster", "linked raster", "changed bytes",
        ],
    )
    fun offersOnlyTheExactCurrentRasterInsideTheWorkspace(case: String) {
        val folder = Files.createDirectory(replay.scope.root.resolve("frames"))
        val actual = folder.resolve("arrival.png")
        checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/arrival-frame.png"))
            .use { Files.copy(it, actual) }
        val digest = artefactDigest(actual)
        val location =
            when (case) {
                "non-file" -> {
                    "https://example.invalid/arrival.png"
                }

                "linked directory" -> {
                    Files
                        .createSymbolicLink(replay.scope.root.resolve("linked-frames"), folder)
                        .resolve(actual.fileName)
                        .toUri()
                        .toASCIIString()
                }

                "missing" -> {
                    folder.resolve("missing.png").toUri().toASCIIString()
                }

                "external raster" -> {
                    val outside =
                        Files.copy(
                            actual,
                            root.toRealPath().parent.resolve(root.fileName.toString() + ".png"),
                        )
                    try {
                        return assertRasterPreviews(case, outside.toUri().toASCIIString(), actual, digest)
                    } finally {
                        Files.delete(outside)
                    }
                }

                "linked raster" -> {
                    Files.createSymbolicLink(folder.resolve("linked.png"), actual).toUri().toASCIIString()
                }

                else -> {
                    actual.toUri().toASCIIString()
                }
            }
        assertRasterPreviews(case, location, actual, digest)
    }

    private fun assertRasterPreviews(
        case: String,
        location: String,
        actual: Path,
        digest: String,
    ) {
        inspected.put("assetRevision", digest)
        if (case == "removed") inspected.put("availability", "removed")
        (inspected.required("receipt") as ObjectNode).put("uri", location).put("digest", digest)
        val linked = inspected.items("previewChoices").single() as ObjectNode
        linked.put("uri", if (case == "different preview") savedFile.toUri().toASCIIString() else location)
        if (case == "different preview kind") linked.put("kind", "metadata-only")
        if (case == "missing preview URI") linked.remove("uri")
        if (case == "changed bytes") {
            checkNotNull(javaClass.getResourceAsStream("/sdk-asset-replies/source.png"))
                .use { Files.copy(it, actual, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        }
        val view = SdkAssetRecords(replay.scope, replay.target).asset(inspected)
        if (case == "current") {
            assertEquals(actual.toUri(), view.previews.single().uri)
            assertEquals(digest, view.previews.single().identity)
        } else {
            assertTrue(view.previews.isEmpty())
        }
    }

    @Test
    fun rejectsAnSdkResultThatSubstitutesAnotherSourceForTheReviewedBeaconAsset() {
        val response = inspected.deepCopy()
        val row = response.required("receipt") as ObjectNode
        row.put(
            "uri",
            replay.scope.root
                .resolve("different-beacon.glb")
                .toUri()
                .toASCIIString(),
        )
        replay.respond("assets.inspect", response)

        val rejected = assets.inspect(selected) as Result.Failure

        assertEquals("sdk.asset", rejected.diagnostics.single().code)
        assertEquals("Sarga returned a different saved asset.", rejected.diagnostics.single().message)
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun requiresASavedBeaconReceiptBeforeInspectingOrOpeningANativeAsset() {
        val unsaved = selected.copy(receiptId = null)
        val target = replay.target
        val grant = ActionGrant(target.workspace, "asset.open-native", true, target.graphFingerprint, "Open Beacon")

        assertEquals("sdk.unsupported", failure(assets.inspect(unsaved)))
        assertEquals("sdk.unsupported", failure(assets.openNative(unsaved, grant)))
        assertEquals(0L, replay.requestCount())
    }

    private fun query(): AssetQuery = AssetQuery(replay.target, null, null, null, null)

    private fun <T> value(result: Result<T>): T = (result as Result.Success).value

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}

internal fun sdkAssetFixture(name: String): JsonNode =
    checkNotNull(SdkAssetInventoryTest::class.java.getResourceAsStream("/sdk-asset-replies/$name"))
        .use { sdkIdeJson.readTree(it) }
