package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Tests the recipe wire contract using the authored Course graph and its retained receipts. */
class SdkUnrealAssetRecipeContractTest {
    @ParameterizedTest
    @ValueSource(strings = ["import", "reimport"])
    fun keepsTheDistinctBlenderProjectAndPriorReceiptPins(action: String) {
        val row = recipe(action)
        val decoded = sdkAssetRecipe(row)
        val native = checkNotNull(decoded.native)
        val pins = row.required("native")

        assertEquals(":course-artefacts/blender-$action", decoded.id)
        assertEquals("unreal-editor", decoded.profile)
        assertEquals("local-project", decoded.destination)
        assertEquals("/Game/Props/Beacon", native.packagePath)
        assertEquals("unreal.import.v1", native.settingsSchema)
        assertEquals("StaticMesh", decoded.settings["assetClass"])
        assertEquals((action == "reimport").toString(), decoded.settings["replaceExisting"])
        assertEquals(sdkIdeText(pins.required("source"), "receiptId"), native.source.receiptId)
        assertEquals(sdkIdeText(pins.required("source"), "digest"), native.source.digest)
        assertEquals(sdkIdeText(pins.required("project"), "receiptId"), native.project.receiptId)
        assertEquals(sdkIdeText(pins.required("project"), "digest"), native.project.digest)
        assertEquals("content", decoded.outputs.single().id)
        if (action == "import") {
            assertNull(native.prior)
            assertEquals(setOf("plan", "project", "asset"), decoded.inputs.map { it.id }.toSet())
        } else {
            val prior = checkNotNull(native.prior)
            assertEquals(sdkIdeText(pins.required("prior"), "receiptId"), prior.receiptId)
            assertEquals(sdkIdeText(pins.required("prior"), "digest"), prior.digest)
            assertEquals(setOf("plan", "project", "asset", "prior"), decoded.inputs.map { it.id }.toSet())
        }
    }

    @ParameterizedTest
    @CsvSource("source,receiptId", "project,digest", "prior,receiptId", "prior,digest")
    fun rejectsANativeRecipeWhenAnSdkInputCannotBePinned(
        slot: String,
        missing: String,
    ) {
        val row = recipe("reimport")
        (row.required("native").required(slot) as ObjectNode).remove(missing)

        val rejected = assertThrows(IllegalArgumentException::class.java) { sdkAssetRecipe(row) }
        assertEquals("Sarga did not return $missing.", rejected.message)
    }

    private fun recipe(action: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-asset-replies/course-unreal-recipe-contract.json"))
            .use { sdkIdeJson.readTree(it).required(action) as ObjectNode }
}
