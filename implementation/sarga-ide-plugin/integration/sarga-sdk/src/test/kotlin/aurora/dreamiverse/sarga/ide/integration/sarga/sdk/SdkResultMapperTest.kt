package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class SdkResultMapperTest {
    private val workspace = WorkspaceRef("review-film", URI.create("file:///projects/review-film"), 1L)
    private val target = TargetRef(workspace, ":animation", "review", "sarga", "graph-1", SourceDialect.KOTLIN)

    @Test
    fun `retains native failure text`() {
        val native = "Sarga could not resolve the selected target."
        val diagnostic = SdkResultMapper().diagnostic(Bytes("$native\n".toByteArray()), target)

        assertEquals("sdk.command", diagnostic.code)
        assertEquals(native, diagnostic.message)
    }

    @Test
    fun `identifies the target when the native response contains no diagnostic`() {
        val diagnostic = SdkResultMapper().diagnostic(Bytes(byteArrayOf()), target)

        assertTrue(diagnostic.message.contains(":animation:review"))
    }
}
