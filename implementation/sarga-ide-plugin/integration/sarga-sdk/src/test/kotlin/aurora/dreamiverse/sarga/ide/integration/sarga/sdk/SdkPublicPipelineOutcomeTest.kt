package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SdkPublicPipelineOutcomeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsPartialRunPathsIncludingReusedPathsInTheSdkReportedOrder() {
        val saved = root.resolve("Lotus Ring/product-studio.blend")
        val frames = root.resolve("Lotus Ring/turntable frames")
        val stderrPath = root.resolve("unrelated-diagnostic.log")
        val log = Files.writeString(root.resolve("owned-run.log"), "Failed after the reported outputs")
        val evidence = ArtefactRef(log.toUri(), "log", artefactDigest(log), null, "owned-run", null)
        val reply = SdkReply(1, "$saved\n$frames\n$saved\n", stderrPath.toString())

        val result = publicPipelineOutcome(reply, evidence)

        assertEquals(1, result.exitCode)
        assertEquals(listOf(saved.toUri(), frames.toUri(), saved.toUri()), result.outputPaths)
        assertEquals(evidence, result.log)
    }
}
