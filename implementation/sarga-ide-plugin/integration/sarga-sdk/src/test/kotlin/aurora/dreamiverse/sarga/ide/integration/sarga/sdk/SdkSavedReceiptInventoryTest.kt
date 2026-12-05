package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
class SdkSavedReceiptInventoryTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var inventory: SdkSavedReceipts
    private lateinit var opened: ObjectNode
    private lateinit var selected: ArtefactRef
    private lateinit var beacon: Path

    @BeforeEach
    fun reopenTheInstalledBeaconReceiptFromItsOriginalBytes() {
        replay = SdkRequestReplay(Files.createDirectory(root.resolve("workspace")), "course")
        replay.announceSession("recorded-beacon-receipts")
        val workspace = replay.scope.root
        Files.writeString(workspace.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        beacon = workspace.resolve("Beacon.glb")
        checkNotNull(javaClass.getResourceAsStream("/sdk-asset-replies/Beacon.glb")).use { Files.copy(it, beacon) }
        opened = sdkAssetFixture("beacon-receipt.json") as ObjectNode
        val row = opened.required("receipt") as ObjectNode
        row.put("uri", beacon.toUri().toASCIIString())
        opened.put("contentUri", beacon.toUri().toASCIIString())
        selected = SdkReceiptRecord(row, replay.scope, "current").summary(replay.target, emptyList()).ref
        inventory = SdkSavedReceipts(replay.channel)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun opensTheCurrentReceiptAndKeepsItsEditorOperationIdentity() {
        val known = selected.copy(producer = "beacon-editor-operation")
        replay.respond("receipts.open", opened)
        val view = value(inventory.open(replay.scope, known))
        assertEquals(known, view.ref)
        assertEquals("current", view.metadata["availability"])
        assertEquals(artefactDigest(beacon), view.ref.identity)
        assertEquals(selected.nativeOperationId, view.ref.nativeOperationId)
        assertEquals(selected.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(selected.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
    }

    @Test
    fun listsTheNextRetainedInventoryPageWithoutInventingReceiptIds() {
        val first = sdkAssetFixture("beacon-receipts.json")
        val second = sdkAssetFixture("beacon-receipts-next.json")
        replay.respond("receipts.list", first)
        replay.respond("receipts.list", second)
        val query = ArtefactQuery(replay.target, selected.format, null, null, limit = 2)
        val page = value(inventory.list(replay.scope, query, emptyList()))
        assertEquals(sdkIdeText(first, "nextCursor"), page.next)
        val next = value(inventory.list(replay.scope, query.copy(cursor = page.next), emptyList()))
        assertEquals(page.revision, next.revision)
        assertEquals(second.items("items").map { sdkIdeText(it, "receiptId") }, next.items.map { it.ref.receiptId })
        assertTrue(
            page.items
                .map { it.ref.receiptId }
                .toSet()
                .intersect(next.items.map { it.ref.receiptId }.toSet())
                .isEmpty(),
        )
        assertFalse(replay.payload(0).has("cursor"))
        assertEquals(page.next, sdkIdeText(replay.payload(1), "cursor"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["known producer", "explicit operation", "unknown producer"])
    fun forwardsAndPreservesTheExactOperationWhenFilteringTheInventory(selection: String) {
        val first = sdkAssetFixture("beacon-receipts.json")
        val known = selected.copy(producer = "beacon-editor-operation")
        val query =
            when (selection) {
                "known producer" -> {
                    ArtefactQuery(replay.target, selected.format, known.producer, null)
                }

                "explicit operation" -> {
                    ArtefactQuery(
                        replay.target,
                        selected.format,
                        known.producer,
                        null,
                        operationId = "native-override",
                    )
                }

                else -> {
                    ArtefactQuery(replay.target, selected.format, "unmapped-native-operation", null)
                }
            }
        replay.respond("receipts.list", first)
        val result = value(inventory.list(replay.scope, query, listOf(known)))
        assertEquals(
            known.producer,
            result.items
                .first()
                .ref.producer,
        )
        val expected =
            when (selection) {
                "known producer" -> selected.nativeOperationId
                "explicit operation" -> "native-override"
                else -> "unmapped-native-operation"
            }
        assertEquals(expected, sdkIdeText(replay.payload(0), "operationId"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["bad cursor", "null cursor", "unavailable list"])
    fun handlesEmptyOrInvalidReceiptContinuationsAndSdkFailures(case: String) {
        val page = sdkAssetFixture("beacon-receipts.json") as ObjectNode
        val query = ArtefactQuery(replay.target, selected.format, null, null)
        when (case) {
            "bad cursor" -> {
                replay.respond("receipts.list", page.put("nextCursor", 5))
                assertThrows(IllegalArgumentException::class.java) { inventory.list(replay.scope, query, emptyList()) }
            }

            "null cursor" -> {
                replay.respond("receipts.list", page.putNull("nextCursor"))
                assertNull(value(inventory.list(replay.scope, query, emptyList())).next)
            }

            else -> {
                replay.fail("receipts.list", "RECEIPT_SCOPE_CHANGED")
                assertEquals("RECEIPT_SCOPE_CHANGED", failure(inventory.list(replay.scope, query, emptyList())))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["replaced", "moved", "removed", "unavailable"])
    fun doesNotOfferBytesForAnUnavailableReceipt(state: String) {
        opened.put("availability", state).remove("contentUri")
        replay.respond("receipts.open", opened)
        val expected = if (state == "replaced") "artefact.modified" else "artefact.$state"
        assertEquals(expected, failure(inventory.open(replay.scope, selected)))
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["receiptId", "digest", "format", "uri", "operationId", "contentUri", "foreign", "symlink"])
    fun refusesDifferentOrNoncanonicalSavedContent(dimension: String) {
        val row = opened.required("receipt") as ObjectNode
        var ref = selected
        when (dimension) {
            "contentUri" -> {
                opened.put("contentUri", "file:///recorded/another.glb")
            }

            "uri" -> {
                row.put("uri", "file:///recorded/another.glb")
            }

            "foreign", "symlink" -> {
                val outside = Files.copy(beacon, root.resolve("outside.glb"))
                val located =
                    if (dimension ==
                        "foreign"
                    ) {
                        outside
                    } else {
                        Files.createSymbolicLink(beacon.resolveSibling("linked.glb"), outside)
                    }
                val uri = located.toUri()
                row.put("uri", uri.toASCIIString())
                opened.put("contentUri", uri.toASCIIString())
                ref = ref.copy(uri = uri)
            }

            else -> {
                row.put(dimension, "b".repeat(64))
            }
        }
        replay.respond("receipts.open", opened)
        assertThrows(IllegalArgumentException::class.java) { inventory.open(replay.scope, ref) }
    }

    @Test
    fun resolvesOnlyTheRequestedReceiptAndDigestOnAFreshHost() {
        val id = checkNotNull(selected.receiptId)
        replay.respond("receipts.open", opened)
        assertEquals(selected, value(inventory.resolve(replay.scope, id, selected.identity)))
        replay.respond("receipts.open", opened)
        assertThrows(
            IllegalArgumentException::class.java,
        ) { inventory.resolve(replay.scope, "foreign", selected.identity) }
        replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
        assertEquals("RECEIPT_NOT_FOUND", failure(inventory.resolve(replay.scope, id, selected.identity)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["replaced", "moved", "removed", "unavailable"])
    fun willNotResolveAFormerReceiptAsAnInputForANewBuild(state: String) {
        val id = checkNotNull(selected.receiptId)
        opened.put("availability", state).remove("contentUri")
        replay.respond("receipts.open", opened)

        val result = inventory.resolve(replay.scope, id, selected.identity)

        assertEquals(if (state == "replaced") "artefact.modified" else "artefact.$state", failure(result))
        assertEquals(id, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(selected.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "0", "1.5", "\"1\""])
    fun rejectsMalformedReceiptVersionsBeforeOfferingACourseAsset(version: String) {
        val row = opened.required("receipt") as ObjectNode
        row.set<JsonNode>("formatVersion", sdkIdeJson.readTree(version))
        replay.respond("receipts.open", opened)

        val rejected =
            assertThrows(IllegalArgumentException::class.java) {
                inventory.open(replay.scope, selected)
            }

        assertEquals("Sarga returned an invalid receipt format version.", rejected.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["current", "removed"])
    fun showsRecordedPreviewCapabilitiesEvenWhenTheNativeAssetWasRemoved(state: String) {
        val projection = sdkAssetFixture("beacon-preview-capabilities.json") as ObjectNode
        projection.set<ObjectNode>("receipt", opened.required("receipt").deepCopy<ObjectNode>())
        projection.put("availability", state)
        if (state == "current") {
            projection.put("contentUri", beacon.toUri().toASCIIString())
        } else {
            projection.remove("contentUri")
        }
        replay.respond("receipts.open", projection)
        val query = ArtefactProjectionQuery(selected, "previewCapabilities")
        val view = value(inventory.project(replay.scope, query))
        assertEquals(selected, view.ref)
        assertEquals(state, view.metadata["availability"])
        val facts = checkNotNull(view.projection)
        assertEquals("previewCapabilities", facts.kind)
        assertEquals(
            projection.required("projection").items("items").map { sdkIdeText(it, "sourceReceiptId") },
            facts.items.map { it.relatedReceiptId },
        )
        assertEquals("previewCapabilities", sdkIdeText(replay.payload(0).required("projection"), "kind"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["foreign workspace", "standalone output", "missing project declaration"])
    fun requiresAnExactSdkWorkspaceAndReceiptBeforeProjectingTheBeaconAsset(reason: String) {
        val subject =
            when (reason) {
                "foreign workspace" -> {
                    val workspace = replay.target.workspace
                    val next = workspace.copy(revision = workspace.revision + 1)
                    selected.copy(target = replay.target.copy(workspace = next))
                }

                "standalone output" -> {
                    selected.copy(receiptId = null)
                }

                else -> {
                    Files.delete(replay.scope.root.resolve("sarga.project.json"))
                    selected
                }
            }

        val result = replay.channel.artefacts.project(ArtefactProjectionQuery(subject, "previewCapabilities"))

        val expected = if (reason == "foreign workspace") "artefact.workspace" else "artefact.projection-unavailable"
        assertEquals(expected, failure(result))
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["receipt removed", "malformed projection", "foreign digest"])
    fun preservesAProjectionFailureForTheExactCourseReceipt(reason: String) {
        val provider = replay.channel.artefacts
        when (reason) {
            "receipt removed" -> {
                replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
            }

            "malformed projection" -> {
                opened.putObject("projection").put("kind", "unexpected")
                replay.respond("receipts.open", opened)
            }

            else -> {
                (opened.required("receipt") as ObjectNode).put("digest", "0".repeat(64))
                replay.respond("receipts.open", opened)
            }
        }

        val result = provider.project(ArtefactProjectionQuery(selected, "previewCapabilities"))

        assertEquals(if (reason == "receipt removed") "RECEIPT_NOT_FOUND" else "artefact.projection", failure(result))
        assertEquals(selected.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(selected.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun cancelsBeforeReadingReceiptInventoryWhenTheEditorInterrupts() {
        val query = ArtefactQuery(replay.target, null, null, null)
        Thread.currentThread().interrupt()
        val result =
            try {
                replay.channel.artefacts.browse(query)
            } finally {
                Thread.interrupted()
            }

        assertEquals(SDK_CANCELLED_CODE, failure(result))
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun rejectsAnSdkCursorWhenOnlyStandaloneSavedOutputsArePresent() {
        Files.delete(replay.scope.root.resolve("sarga.project.json"))
        val standalone = selected.copy(receiptId = null, nativeOperationId = null)
        val provider = replay.channel.artefacts
        provider.record(standalone)
        val query = ArtefactQuery(replay.target, standalone.format, null, null)

        val first = value(provider.browse(query))

        assertEquals(listOf(standalone), first.items.map { it.ref })
        assertNull(first.next)
        assertEquals("artefact.cursor", failure(provider.browse(query.copy(cursor = "expired-sdk-page"))))
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["project removed", "saved file removed"])
    fun keepsTheOriginalReasonWhenAnSdkOutputCanNoLongerBeOpened(reason: String) {
        val provider = replay.channel.artefacts
        if (reason == "project removed") {
            Files.delete(replay.scope.root.resolve("sarga.project.json"))
        } else {
            Files.delete(beacon)
            replay.respond("receipts.open", opened)
        }

        val result = provider.open(selected)

        assertEquals(if (reason == "project removed") "artefact.inventory" else "artefact.removed", failure(result))
        assertEquals(if (reason == "project removed") 0L else 1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["recorded", "unavailable file", "unrelated native error", "removed projection"])
    fun onlyReconstructsTheVerifiedCourseIndexWhenTheSdkRejectsItsProjectionKind(reason: String) {
        val response = courseArchive()
        val source =
            SdkReceiptRecord(response.required("receipt"), replay.scope, "current")
                .summary(replay.target, emptyList())
                .ref
        val query = ArtefactProjectionQuery(source, "planDeclarations")
        when (reason) {
            "recorded" -> {
                replay.fail("receipts.open", "RECEIPT_PROJECTION_INVALID")
                replay.respond("receipts.open", response)
            }

            "unavailable file" -> {
                replay.fail("receipts.open", "RECEIPT_PROJECTION_INVALID")
                replay.fail("receipts.open", "RECEIPT_NOT_CURRENT")
            }

            "unrelated native error" -> {
                replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
            }

            else -> {
                response.put("availability", "replaced").remove("contentUri")
                replay.respond("receipts.open", response)
            }
        }

        val result = replay.channel.artefacts.project(query)

        when (reason) {
            "recorded" -> {
                val reopened = value(result)
                assertTrue(reopened.reconstructed)
                val declaration = checkNotNull(reopened.projection).items.single()
                assertEquals(":course-play", declaration.id)
                assertEquals("example.CoursePlan", declaration.attributes["providerClass"])
            }

            "unavailable file" -> {
                assertEquals("RECEIPT_NOT_CURRENT", failure(result))
            }

            "unrelated native error" -> {
                assertEquals("RECEIPT_NOT_FOUND", failure(result))
            }

            else -> {
                assertEquals("artefact.modified", failure(result))
            }
        }
        assertEquals(source.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        if (reason == "recorded" || reason == "unavailable file") {
            assertEquals(2L, replay.requestCount())
            assertFalse(replay.payload(1).has("projection"))
        } else {
            assertEquals(1L, replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["foreign target", "relative locator", "unknown availability", "malformed digest"])
    fun refusesToListAnInvalidBeaconReceiptAsSelectableEvidence(field: String) {
        val inventoryPage = sdkAssetFixture("beacon-receipts.json") as ObjectNode
        val row = inventoryPage.items("items").first() as ObjectNode
        when (field) {
            "foreign target" -> row.put("targetId", ":other")
            "relative locator" -> row.put("uri", "Beacon.glb")
            "unknown availability" -> row.put("availability", "pending")
            else -> row.put("digest", "unverified")
        }
        replay.respond("receipts.list", inventoryPage)
        val query = ArtefactQuery(replay.target, selected.format, null, null)

        val rejected =
            assertThrows(IllegalArgumentException::class.java) {
                inventory.list(replay.scope, query, emptyList())
            }

        assertEquals("Sarga returned an unrelated or invalid artefact receipt.", rejected.message)
        assertEquals(1L, replay.requestCount())
    }

    private fun courseArchive(): ObjectNode {
        val embedded = "/sdk-build-observations/"
        val archive = replay.scope.root.resolve("plan.jar")
        checkNotNull(javaClass.getResourceAsStream(embedded + "plan.jar")).use { Files.copy(it, archive) }
        val events =
            checkNotNull(javaClass.getResourceAsStream(embedded + "events.json"))
                .use { sdkIdeJson.readTree(it) }
        val native =
            events
                .last()
                .items("receipts")
                .last()
                .deepCopy<ObjectNode>()
        native.put("uri", archive.toUri().toASCIIString())
        return sdkIdeJson
            .createObjectNode()
            .put("availability", "current")
            .put("contentUri", archive.toUri().toASCIIString())
            .set<ObjectNode>("receipt", native)
    }

    private fun <T> value(result: Result<T>): T = (result as Result.Success).value

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
