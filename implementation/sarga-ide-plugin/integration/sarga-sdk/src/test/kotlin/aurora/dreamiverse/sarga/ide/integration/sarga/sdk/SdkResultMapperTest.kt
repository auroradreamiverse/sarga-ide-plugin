package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.file.Files
import java.nio.file.Path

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
    fun usesTheFileContextWhenANativeArchiveChannelHasNoErrorMessage(
        @TempDir root: Path,
    ) {
        val log = Files.writeString(root.resolve("run.log"), "Sarga workspace output")
        val channel = Files.newByteChannel(log)
        channel.close()
        val failure = assertThrows<ClosedChannelException> { channel.read(ByteBuffer.allocate(1)) }
        val result = sdkFailure("artefact.read", failure, "The saved artefact could not be read.") as Result.Failure

        assertEquals("artefact.read", result.diagnostics.single().code)
        assertEquals("The saved artefact could not be read.", result.diagnostics.single().message)
    }

    @Test
    fun `identifies the target when the native response contains no diagnostic`() {
        val diagnostic = SdkResultMapper().diagnostic(Bytes(byteArrayOf()), target)

        assertTrue(diagnostic.message.contains(":animation:review"))
    }
}
