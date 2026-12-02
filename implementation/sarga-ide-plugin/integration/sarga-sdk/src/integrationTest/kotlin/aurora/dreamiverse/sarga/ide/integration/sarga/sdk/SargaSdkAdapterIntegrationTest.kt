package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SargaSdkAdapterIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `binds the installed SDK and exposes discovered commands`() {
        val target = target()
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val capabilities = value(providers.project.capabilities(target))

            assertTrue(capabilities.revision.isNotBlank())
            assertTrue("modules list" in capabilities.available)
            assertTrue("compile" in capabilities.available)
            assertTrue("run pipeline list" in capabilities.available)
            assertTrue(capabilities.available.any { it.startsWith("sarga.") })
        }
    }

    @Test
    fun `reports the missing live analysis capability through the typed API`() {
        val target = target()
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val source = SourceSnapshot(target, directory.resolve("Review.sarga").toUri(), 1L, "val review = true")
            val missing = providers.language.analyse(source) as Result.Failure

            assertEquals("sdk.unsupported", missing.diagnostics.single().code)
        }
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        return TargetRef(workspace, ":", "main", System.getenv("SARGA_SDK_EXECUTABLE"), "review-1", SourceDialect.KOTLIN)
    }

    private fun <T> value(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
