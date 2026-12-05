package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.authoring.analysis.AnalysisService
import aurora.dreamiverse.sarga.ide.service.authoring.completion.CompletionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_LEGACY_SDK_EXECUTABLE", matches = ".+")
class AuthoringClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `preserves SDK diagnostics and rejects changed or closed unsaved documents`() {
        SargaSdkAdapter().use { sdk ->
            val client = AuthoringClient(AnalysisService(sdk), CompletionService())
            val source = SourceSnapshot(target(root), root.resolve("Workflow.sarga").toUri(), 8, "val workflow = pip")
            val cursor = source.text.length
            val query = SourceQuery(source, "definition", cursor, null, null, null)
            assertEquals("sdk.unsupported", failure(client.update(source)))
            assertEquals("sdk.unsupported", failure(client.complete(source, cursor)))
            assertEquals("sdk.unsupported", failure(client.resolve(source, cursor, "pipeline")))
            assertEquals("sdk.unsupported", failure(client.navigate(query)))
            assertEquals("sdk.unsupported", failure(client.edit(query.copy(action = "rename", text = "preview"))))

            val newer = source.copy(version = 9, text = "val workflow = pipeline")
            assertEquals("sdk.unsupported", failure(client.update(newer)))
            assertEquals("analysis.stale", failure(client.resolve(source, cursor, "pipeline")))
            client.close(newer)
            assertEquals("analysis.stale", failure(client.complete(newer, newer.text.length)))
            assertFalse(Files.exists(Path.of(source.uri)))
        }
    }

    private fun target(project: Path): TargetRef =
        TargetRef(
            WorkspaceRef("gallery", project.toUri(), 1),
            ":",
            "main",
            System.getenv("SARGA_LEGACY_SDK_EXECUTABLE"),
            "graph",
            SourceDialect.KOTLIN,
        )

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
