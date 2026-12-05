package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI

/** Replays the LotusRing JVM API page returned by the installed SDK's receipts.open operation. */
class SdkReceiptProjectionTest {
    private val page =
        checkNotNull(javaClass.getResourceAsStream("/sdk-receipt-projections/lotus-jvm-api.json")).use {
            sdkIdeJson.readTree(it) as ObjectNode
        }
    private val query =
        ArtefactProjectionQuery(
            ArtefactRef(
                URI("file:///lotus-ring/classes.jar"),
                "jvm-class-archive",
                "cf4e0faa52cafefa752e834f4a0249b46d115888cdf19d6e1bc68597c2cccc8f",
                target = null,
                producer = "sarga.compilation.installed",
                source = null,
                receiptId = "eeb85960-6bbe-422c-a9ce-dddc2083e9c7.compile",
            ),
            "jvmApi",
            limit = 1,
        )

    @Test
    fun keepsTheRealLotusTypeAndItsContinuation() {
        val projection = SdkReceiptProjection.read(query, page)
        val lotus = projection.items.single()
        assertEquals("artwork.lotus.LotusLibrary", lotus.id)
        assertEquals("reconstructed", lotus.provenance)
        assertEquals(
            mapOf(
                "superclass" to "java.lang.Object",
                "interfaces" to "aurora.dreamiverse.sarga.libraries.core.registry.CreativeExtension",
            ),
            lotus.attributes,
        )
        assertEquals(
            listOf("<init>()V", "register(Laurora/dreamiverse/sarga/libraries/core/registry/RegistryBuilder;)V"),
            lotus.members,
        )
        assertEquals(projection.revision + ".1", projection.nextCursor)
        page.remove("nextCursor")
        val last = SdkReceiptProjection.read(query, page)
        assertNull(last.nextCursor)
        assertEquals(projection.items, last.items)
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "0", "false", "{}", "[]", "\"\""])
    fun rejectsMalformedContinuationInsteadOfSilentlyDroppingLaterTypes(cursor: String) {
        page.replace("nextCursor", sdkIdeJson.readTree(cursor))
        val failure = assertThrows(IllegalArgumentException::class.java) { SdkReceiptProjection.read(query, page) }
        assertEquals("Sarga did not return nextCursor.", failure.message)
    }

    @Test
    fun rejectsACursorThatRepeatsTheRequestedPage() {
        val continuation = query.copy(cursor = page.required("nextCursor").textValue())
        val failure =
            assertThrows(IllegalArgumentException::class.java) { SdkReceiptProjection.read(continuation, page) }
        assertEquals("The receipt projection cursor did not advance.", failure.message)
    }

    @Test
    fun keepsTheNativeMeshLocatorAndDigestFromTheVerifiedCourseReceipt() {
        val inventory = courseInventory()
        val nativeQuery = query.copy(kind = "nativeInventory")
        val projected = SdkReceiptProjection.read(nativeQuery, inventory).items.single()
        val original = inventory.items("items").single()
        assertEquals(sdkIdeText(original, "relativeLocator"), projected.relativeLocator)
        assertEquals(sdkIdeText(original, "digest"), projected.digest)
        assertEquals(sdkIdeText(original, "entryId"), projected.id)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/outside/Beacon.uasset", "C:/outside/Beacon.uasset", "Content\\Beacon.uasset", "../Beacon.uasset",
            "Content/../../Beacon.uasset", "Content//Beacon.uasset", "./Beacon.uasset",
        ],
    )
    fun refusesANativeChildLocatorOutsideTheRecordedOutput(locator: String) {
        val inventory = courseInventory()
        (inventory.items("items").single() as ObjectNode).put("relativeLocator", locator)
        val rejected =
            assertThrows(IllegalArgumentException::class.java) {
                SdkReceiptProjection.read(query.copy(kind = "nativeInventory"), inventory)
            }
        assertTrue(rejected.message.orEmpty().contains("native inventory"))
    }

    @Test
    fun refusesASubstitutedProjectionVersionKindProvenanceOrPageSize() {
        val observed = page.deepCopy()
        val version = page.deepCopy().put("version", 1.0)
        val kind = page.deepCopy().put("kind", "nativeInventory")
        val provenance = page.deepCopy()
        (provenance.items("items").single() as ObjectNode).put("provenance", "unverified")
        observed.withArray("items").add(observed.items("items").single().deepCopy<ObjectNode>())
        for (invalid in listOf(version, kind, provenance, observed)) {
            assertThrows(IllegalArgumentException::class.java) { SdkReceiptProjection.read(query, invalid) }
        }
    }

    @Test
    fun preservesTheAuthoredRangeAndItsRevisionOnTheLotusDeclaration() {
        val record = authoredLotus()
        val reference =
            SdkReceiptProjection
                .read(query, record)
                .items
                .single()
                .authored
                .single()
        assertEquals(URI("file:///lotus-ring/src/main/sarga/artwork/lotus/LotusLibrary.sarga"), reference.uri)
        assertEquals("lotus-source", reference.revision)
        assertEquals(5, reference.line)
        assertEquals(1, reference.column)
        val range = checkNotNull(reference.range)
        assertEquals(4, range.startLine)
        assertEquals(0, range.startCharacter)
        assertEquals(5, range.endLine)
        assertEquals(2, range.endCharacter)
        val authored =
            record
                .items("items")
                .single()
                .items("authored")
                .single() as ObjectNode
        authored.putNull("range")
        val point =
            SdkReceiptProjection
                .read(query, record)
                .items
                .single()
                .authored
                .single()
        assertEquals(reference.copy(range = null), point)
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["uri", "range uri", "revision", "line", "column", "column without line", "reversed", "fraction"],
    )
    fun refusesAnAuthoredRangeFromAnotherDocumentOrWithInvalidCoordinates(dimension: String) {
        val record = authoredLotus()
        val authored =
            record
                .items("items")
                .single()
                .items("authored")
                .single() as ObjectNode
        val range = authored.required("range") as ObjectNode
        val start = range.required("start") as ObjectNode
        val end = range.required("end") as ObjectNode
        when (dimension) {
            "uri" -> authored.put("uri", "LotusLibrary.sarga")
            "range uri" -> range.put("uri", "file:///lotus-ring/src/main/sarga/artwork/moon/MoonLibrary.sarga")
            "revision" -> range.put("revision", "stale-source")
            "line" -> authored.put("line", 0)
            "column" -> authored.put("column", 0)
            "column without line" -> authored.remove("line")
            "reversed" -> end.put("line", 3)
            else -> start.put("line", 4.5)
        }
        assertThrows(IllegalArgumentException::class.java) { SdkReceiptProjection.read(query, record) }
    }

    @ParameterizedTest
    @CsvSource(
        "inventory digest,digest,Sarga returned an invalid native inventory digest.",
        "inventory receipt,childReceiptId,Sarga did not return childReceiptId.",
        "JVM superclass,superclass,Sarga did not return superclass.",
        "source revision,revision,Sarga did not return revision.",
        "range revision,revision,Sarga did not return revision.",
    )
    fun refusesMalformedOptionalMetadataWithoutDiscardingTheReportedField(
        scenario: String,
        field: String,
        message: String,
    ) {
        val inventory = scenario.startsWith("inventory")
        val projection = if (inventory) courseInventory() else authoredLotus()
        val item = projection.items("items").single() as ObjectNode
        val row =
            when (scenario) {
                "source revision" -> item.items("authored").single() as ObjectNode
                "range revision" -> item.items("authored").single().required("range") as ObjectNode
                else -> item
            }
        when (scenario) {
            "inventory digest" -> row.put(field, "different")
            "inventory receipt" -> row.put(field, " ")
            else -> row.put(field, 3)
        }
        val selection = if (inventory) query.copy(kind = "nativeInventory") else query
        val declined =
            assertThrows(IllegalArgumentException::class.java) {
                SdkReceiptProjection.read(selection, projection)
            }
        assertEquals(message, declined.message)
    }

    @Test
    fun rejectsAnAuthoredRangeThatMovesBackwardWithinOneLine() {
        val record = authoredLotus()
        val range =
            record
                .items("items")
                .single()
                .items("authored")
                .single()
                .required("range")
        (range.required("start") as ObjectNode).put("character", 6)
        (range.required("end") as ObjectNode).put("line", 4)

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                SdkReceiptProjection.read(query, record)
            }

        assertEquals("The projected source range ends before it starts.", failure.message)
    }

    @Test
    fun keepsTheLotusInterfaceAndSourceUriWhenOptionalPointAndSuperclassAreAbsent() {
        val record = authoredLotus()
        val item = record.items("items").single() as ObjectNode
        item.remove("superclass")
        (item.items("authored").single() as ObjectNode).remove(listOf("line", "column", "range"))

        val projected = SdkReceiptProjection.read(query, record).items.single()

        assertEquals("artwork.lotus.LotusLibrary", projected.id)
        assertFalse(projected.attributes.containsKey("superclass"))
        assertTrue(projected.attributes.getValue("interfaces").endsWith("CreativeExtension"))
        val source = projected.authored.single()
        assertEquals(URI("file:///lotus-ring/src/main/sarga/artwork/lotus/LotusLibrary.sarga"), source.uri)
        assertNull(source.line)
        assertNull(source.column)
        assertNull(source.range)
    }

    @Test
    fun keepsAnInventoryLocatorWithoutInventingAnOptionalChildDigest() {
        val receipt = courseInventory()
        val item = receipt.items("items").single() as ObjectNode
        item.remove(listOf("digest", "childReceiptId"))

        val projected = SdkReceiptProjection.read(query.copy(kind = "nativeInventory"), receipt).items.single()

        assertEquals(sdkIdeText(item, "relativeLocator"), projected.relativeLocator)
        assertNull(projected.digest)
        assertNull(projected.relatedReceiptId)
    }

    @Test
    fun rejectsAnSdkProjectionKindTheEditorCannotPresent() {
        val result = page.deepCopy().put("kind", "vendor-inventory")

        val problem =
            assertThrows(IllegalStateException::class.java) {
                SdkReceiptProjection.read(query.copy(kind = "vendor-inventory"), result)
            }

        assertEquals("The SDK returned an unknown receipt projection kind.", problem.message)
    }

    @Test
    fun retainsAnAuthoredLotusRangeEntirelyOnOneLine() {
        val record = authoredLotus()
        val authored =
            record
                .items("items")
                .single()
                .items("authored")
                .single()
        val range = authored.required("range")
        (range.required("end") as ObjectNode).put("line", 4)

        val result =
            SdkReceiptProjection
                .read(query, record)
                .items
                .single()
                .authored
                .single()
        val resolved = checkNotNull(result.range)

        assertEquals(4, resolved.startLine)
        assertEquals(4, resolved.endLine)
        assertEquals(2, resolved.endCharacter)
    }

    private fun authoredLotus(): ObjectNode {
        val file = "file:///lotus-ring/src/main/sarga/artwork/lotus/LotusLibrary.sarga"
        val updated = page.deepCopy()
        val item = updated.items("items").single() as ObjectNode
        val source =
            item
                .putArray("authored")
                .addObject()
                .put("uri", file)
                .put("revision", "lotus-source")
                .put("line", 5)
                .put("column", 1)
        val range = source.putObject("range").put("uri", file).put("revision", "lotus-source")
        range.putObject("start").put("line", 4).put("character", 0)
        range.putObject("end").put("line", 5).put("character", 2)
        return updated
    }

    private fun courseInventory() =
        checkNotNull(javaClass.getResourceAsStream("/sdk-batch/course-native-inventory.json")).use {
            sdkIdeJson.readTree(it)
        }
}
