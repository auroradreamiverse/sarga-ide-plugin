package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class ArtefactFormatResolverTest {
    private val plan = ArtefactRef(URI("file:///project/build/shot.plan"), "plan", "saved", null, "produce-plan", null)
    private val resolver = ArtefactFormatResolver()

    @Test
    fun `preserves the receipt and hides the structured content for an unknown schema`() {
        val preview = ArtefactView(plan, mapOf("inspectionSchema" to "2", "format" to "plan"),
            listOf(plan), emptyList(), "render frame", true, emptyList())
        val result = resolver.interpret(preview, plan) as Result.Success
        assertEquals(plan, result.value.ref)
        assertEquals("plan", result.value.metadata["format"])
        assertTrue(result.value.entries.isEmpty())
        assertNull(result.value.representation)
        assertFalse(result.value.reconstructed)
        assertEquals("artefact.metadata-only", result.value.diagnostics.single().code)
    }

    @Test
    fun `rejects content with a different output identity`() {
        val preview = ArtefactView(plan, mapOf("inspectionSchema" to "1"),
            emptyList(), emptyList(), "render frame", false, emptyList())
        val result = resolver.interpret(preview, plan.copy(identity = "changed")) as Result.Failure
        assertEquals("artefact.identity", result.diagnostics.single().code)
    }
}
