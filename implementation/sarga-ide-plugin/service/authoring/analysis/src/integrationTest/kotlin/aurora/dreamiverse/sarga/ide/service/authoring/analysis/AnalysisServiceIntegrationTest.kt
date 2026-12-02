package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class AnalysisServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reports missing live SDK capabilities and checks the current document before requests`() {
        val target = TargetRef(WorkspaceRef("review", root.toUri(), 1), ":art", "main",
            System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN)
        val source = SourceSnapshot(target, root.resolve("Ring.sarga").toUri(), 1, "val ring = ")
        SargaSdkAdapter().use { sdk ->
            val service = AnalysisService(sdk)
            val action = SourceQuery(source, "definition", 4, Range(4, 8), null, null)
            assertEquals("analysis.stale", failure(service.navigate(action)))
            assertEquals("sdk.unsupported", failure(service.update(source)))
            assertEquals("analysis.position", failure(service.symbols(source, source.text.length + 1)))
            assertEquals("sdk.unsupported", failure(service.symbols(source, 4)))
            assertEquals("sdk.unsupported", failure(service.navigate(action)))
            assertEquals("sdk.unsupported", failure(service.edit(action.copy(action = "rename", text = "setting"))))
            val current = source.copy(version = 2, text = "val ring = 1")
            assertEquals("sdk.unsupported", failure(service.update(current)))
            assertEquals("analysis.stale", failure(service.edit(action)))
            service.close(current)
            assertEquals("analysis.stale", failure(service.symbols(current, 4)))
        }
        assertFalse(Files.exists(Path.of(source.uri)))
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
