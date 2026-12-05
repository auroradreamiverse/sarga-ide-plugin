package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkAssetRecipeReviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var assets: SdkAssets
    private lateinit var inspected: ObjectNode
    private lateinit var catalogue: ObjectNode
    private lateinit var recipe: AssetRecipe
    private lateinit var source: ArtefactRef
    private lateinit var request: AssetConversion

    @BeforeEach
    fun selectTheInstalledSdkImageImportRecipe() {
        replay = SdkRequestReplay(root, "main")
        replay.announceSession("recorded-image-recipe")
        val workspace = replay.scope.root
        Files.writeString(workspace.resolve("sarga.project.json"), """{"targets":[{"id":":main"}]}""")
        val bundle = Files.createDirectory(workspace.resolve("verified-images"))
        checkNotNull(javaClass.getResourceAsStream("/sdk-asset-replies/source.png"))
            .use { Files.copy(it, bundle.resolve("source.png")) }
        assets = SdkAssets(replay.channel)
        inspected = sdkAssetFixture("image.inspect.json") as ObjectNode
        (inspected.required("receipt") as ObjectNode).put("uri", bundle.toUri().toASCIIString())
        source = SdkAssetRecords(replay.scope, replay.target).asset(inspected).asset
        catalogue = sdkAssetFixture("image.recipes.json") as ObjectNode
        recipe = sdkAssetRecipe(catalogue.items("items").single())
        val grant =
            ActionGrant(replay.target.workspace, "asset.convert", true, replay.target.graphFingerprint, "review-image")
        request = AssetConversion(source, replay.target, recipe.id, null, grant, recipe)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun preservesTheActualImageRecipePortsDestinationAndEffectiveSettingsAcrossPages() {
        val continuation = catalogue.deepCopy().put("nextCursor", "after-empty-page")
        continuation.putArray("items")
        replay.respond("assets.inspect", inspected)
        replay.respond("assets.recipes.list", continuation)
        replay.respond("assets.recipes.list", catalogue)
        val view = (assets.inspect(source) as Result.Success).value
        assertEquals(recipe, view.recipes.single())
        assertEquals("import", recipe.action)
        assertEquals("local-project", recipe.destination)
        assertEquals("image.import", recipe.settings["operationId"])
        assertTrue(recipe.inputs.isNotEmpty())
        assertTrue(recipe.outputs.isNotEmpty())
        assertEquals(source.receiptId, sdkIdeText(replay.payload(1), "assetId"))
        assertEquals(source.identity, sdkIdeText(replay.payload(1), "assetRevision"))
        assertFalse(replay.payload(1).has("cursor"))
        assertEquals("after-empty-page", sdkIdeText(replay.payload(2), "cursor"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["cursor", "repeated cursor", "revision", "duplicate recipe", "non-text settings"])
    fun refusesAmbiguousRecipePagesForTheReviewedImage(dimension: String) {
        val first = catalogue.deepCopy().put("nextCursor", "after-image")
        val second = catalogue.deepCopy()
        if (dimension != "duplicate recipe") second.putArray("items")
        when (dimension) {
            "cursor" -> {
                first.put("nextCursor", 4)
            }

            "repeated cursor" -> {
                second.put("nextCursor", "after-image")
            }

            "revision" -> {
                second.put("revision", "another-catalogue")
            }

            "non-text settings" -> {
                val settings = first.items("items").single().required("settings") as ObjectNode
                settings.put("operationVersion", 1)
            }
        }
        replay.respond("assets.inspect", inspected)
        replay.respond("assets.recipes.list", first)
        replay.respond("assets.recipes.list", second)
        assertEquals("sdk.asset", failure(assets.inspect(source)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["no review", "untrusted", "target", "receipt", "recipe", "destination", "prerequisite"])
    fun rejectsAnUnapprovedOrInconsistentImageConversionWithoutAdmittingNativeWork(dimension: String) {
        val wrong =
            when (dimension) {
                "no review" -> {
                    request.copy(reviewedRecipe = null)
                }

                "untrusted" -> {
                    request.copy(grant = request.grant.copy(trusted = false))
                }

                "target" -> {
                    request.copy(source = source.copy(target = replay.target.copy(target = "other")))
                }

                "receipt" -> {
                    request.copy(source = source.copy(receiptId = null))
                }

                "recipe" -> {
                    request.copy(recipe = ":picture/other")
                }

                "destination" -> {
                    request.copy(
                        destination =
                            replay.scope.root
                                .resolve("different.png")
                                .toUri(),
                    )
                }

                else -> {
                    request.copy(
                        reviewedRecipe =
                            recipe.copy(
                                prerequisites = listOf(sdkDiagnostic("media", "Missing renderer.")),
                            ),
                    )
                }
            }
        val events = assets.convert(wrong).events().use { it.toList() }
        val expected =
            when (dimension) {
                "no review" -> "sdk.unsupported"
                "untrusted" -> "asset.unapproved"
                else -> "asset.recipe-selection"
            }
        assertEquals(expected, failure(checkNotNull(events.last().terminal)))
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun reportsTheWithdrawnImageReceiptBeforeAdmittingTheReviewedImport() {
        replay.fail("receipts.open", "RECEIPT_NOT_CURRENT")

        val terminal = completed().last()

        assertEquals("RECEIPT_NOT_CURRENT", failure(checkNotNull(terminal.terminal)))
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(source.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun requiresTheSelectedProjectBeforeAdmittingTheReviewedImport() {
        Files.delete(replay.scope.root.resolve("sarga.project.json"))

        val terminal = completed().last()

        assertEquals("sdk.unsupported", failure(checkNotNull(terminal.terminal)))
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun preservesTheOriginalNativeAdmissionDenialAndDoesNotInventAnOutput() {
        queueOpen()
        replay.fail("assets.apply", "ASSET_RECIPE_STALE")
        val finished = completed().last()
        assertEquals("ASSET_RECIPE_STALE", failure(checkNotNull(finished.terminal)))
        assertTrue(finished.outputs.isEmpty())
        assertApprovedPayload()
    }

    @Test
    fun publishesTheActualImportedImageReceiptAndVerifiedPredecessor() {
        val rows = recordedApply()
        queueApply(rows)
        val events = completed()
        val finished = events.last()
        val view = (finished.terminal as Result.Success).value
        val expected = rows.last().items("receipts").single()
        assertEquals(OperationPhase.COMPLETED, finished.phase)
        assertEquals(sdkIdeText(expected, "receiptId"), view.asset.receiptId)
        assertEquals(sdkIdeText(expected, "digest"), view.asset.identity)
        assertEquals(listOf(view.asset), finished.outputs)
        assertEquals(listOf(source), view.dependencies)
        assertEquals(recipe.settings, view.settings)
        val dependency = checkNotNull(view.provenance).dependencies.single { it.receiptId == source.receiptId }
        assertEquals(source.identity, dependency.digest)
        assertEquals("current", dependency.availability)
        assertTrue(events.any { it.stage == "import/import" && it.phase == OperationPhase.RUNNING })
        assertApprovedPayload()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "assetId",
            "assetRevision",
            "recipeId",
            "recipeRevision",
            "settings",
            "replaced output",
            "lineage",
            "foreign output",
        ],
    )
    fun refusesCompletionThatChangedTheReviewedRecipeSourceOrOutput(dimension: String) {
        val rows = recordedApply()
        val body = rows.last().required("result") as ObjectNode
        val output = rows.last().items("receipts").single() as ObjectNode
        when (dimension) {
            "settings" -> (body.required("effectiveSettings") as ObjectNode).put("operationVersion", "2")
            "replaced output" -> output.put("digest", "e".repeat(64))
            "lineage" -> output.putArray("dependencyReceiptIds").add("foreign")
            "foreign output" -> output.put("operationId", "foreign")
            else -> body.put(dimension, "foreign")
        }
        queueApply(rows)
        val finished = completed().last()
        assertEquals(OperationPhase.FAILED, finished.phase)
        val diagnostic = (finished.terminal as Result.Failure).diagnostics.single()
        assertEquals("sdk.operation", diagnostic.code)
        val expected =
            when (dimension) {
                "assetId", "assetRevision" -> "different source"
                "recipeId", "recipeRevision" -> "different asset recipe revision"
                "settings" -> "different asset recipe settings"
                "foreign output" -> "unrelated retained input"
                else -> "changed an asset output receipt"
            }
        assertTrue(diagnostic.message.contains(expected))
    }

    @ParameterizedTest
    @ValueSource(strings = ["failed", "cancelled", "reused input", "changed reused input"])
    fun preservesObservedNewOutputsAndNeverPublishesHistoricalInputsAsNew(dimension: String) {
        val rows = recordedApply()
        val terminal = rows.last()
        when (dimension) {
            "failed", "cancelled" -> {
                terminal.put("status", dimension)
                terminal.putArray("receipts")
                terminal
                    .putArray("diagnostics")
                    .addObject()
                    .put("code", "IMAGE_NATIVE_RESULT")
                    .put("message", "The image conversion did not complete.")
            }

            else -> {
                val prior = inspected.required("receipt").deepCopy<ObjectNode>()
                prior.put("producedOrReused", "reused")
                if (dimension == "changed reused input") prior.put("digest", "e".repeat(64))
                terminal.withArray("receipts").add(prior)
            }
        }
        val exit = if (dimension in setOf("failed", "cancelled")) sdkIdeFailureExit(dimension) else 0
        queueApply(rows, exit)
        val finished = completed().last()
        assertFalse(finished.outputs.any { it.receiptId == source.receiptId })
        when (dimension) {
            "reused input" -> {
                assertEquals(OperationPhase.COMPLETED, finished.phase)
            }

            "changed reused input" -> {
                assertEquals(OperationPhase.FAILED, finished.phase)
            }

            else -> {
                assertEquals(
                    if (dimension ==
                        "cancelled"
                    ) {
                        OperationPhase.CANCELLED
                    } else {
                        OperationPhase.FAILED
                    },
                    finished.phase,
                )
                assertEquals("IMAGE_NATIVE_RESULT", failure(checkNotNull(finished.terminal)))
                assertEquals(1, finished.outputs.size)
            }
        }
    }

    @ParameterizedTest
    @CsvSource("reused,REUSED", "unexecuted,SKIPPED", "failed,FAILED", "cancelled,CANCELLED")
    fun preservesTheSdkImageConversionStagePhase(
        state: String,
        phase: OperationPhase,
    ) {
        val rows = recordedApply()
        val latest = rows.first().put("state", state)
        val stage = sdkIdeText(latest, "stageId")
        val interrupted = state == "failed" || state == "cancelled"
        if (interrupted) {
            val end = rows.last().put("status", state).putNull("result")
            end.putArray("receipts")
            end
                .putArray("diagnostics")
                .addObject()
                .put("code", "IMAGE_NATIVE_RESULT")
                .put("message", "The SDK stopped the reviewed image conversion.")
            queueApply(listOf(latest, end), sdkIdeFailureExit(state))
        } else {
            queueApply(rows)
        }

        val observed = completed()

        assertTrue(observed.any { it.stage == stage && it.phase == phase })
        assertEquals(if (interrupted) phase else OperationPhase.COMPLETED, observed.last().phase)
        assertEquals(!interrupted, observed.last().outputs.isNotEmpty())
    }

    @Test
    fun rejectsAnUnknownAssetStageStateWithoutReportingAnOutput() {
        val rows = recordedApply()
        rows.first().put("state", "queued").putArray("receipts")
        queueApply(rows)

        val finished = completed().last()

        assertEquals(OperationPhase.FAILED, finished.phase)
        val result = checkNotNull(finished.terminal) as Result.Failure
        assertEquals(
            "Sarga returned an unknown asset conversion stage state: queued.",
            result.diagnostics.single().message,
        )
        assertTrue(finished.outputs.isEmpty())
    }

    private fun queueOpen() {
        val response =
            sdkIdeJson
                .createObjectNode()
                .put(
                    "availability",
                    "current",
                ).put("contentUri", source.uri.toASCIIString())
        response.set<JsonNode>("receipt", inspected.required("receipt"))
        replay.respond("receipts.open", response)
    }

    private fun queueApply(
        rows: List<ObjectNode>,
        exit: Int = 0,
    ) {
        queueOpen()
        val admitted = sdkAssetFixture("image-apply-admission.json") as ObjectNode
        (admitted.required("result") as ObjectNode).put("hostGeneration", "recorded-image-recipe")
        replay.records("assets.apply", listOf(admitted), 0)
        replay.records("operation.observe", rows, exit)
    }

    private fun recordedApply(): List<ObjectNode> = sdkAssetFixture("image-apply.observe.json").map { it as ObjectNode }

    private fun completed(): List<OperationEvent<AssetView>> = assets.convert(request).events().use { it.toList() }

    private fun assertApprovedPayload() {
        val payload = replay.payload(1)
        assertEquals(source.receiptId, sdkIdeText(payload, "assetId"))
        assertEquals(source.identity, sdkIdeText(payload, "assetRevision"))
        assertEquals(recipe.id, sdkIdeText(payload, "recipeId"))
        assertEquals(recipe.revision, sdkIdeText(payload, "recipeRevision"))
        assertEquals(recipe.destination, sdkIdeText(payload, "destinationId"))
        assertEquals(recipe.profile, sdkIdeText(payload, "profileId"))
        assertEquals(recipe.settings, sdkAssetSettings(payload.required("settings")))
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
