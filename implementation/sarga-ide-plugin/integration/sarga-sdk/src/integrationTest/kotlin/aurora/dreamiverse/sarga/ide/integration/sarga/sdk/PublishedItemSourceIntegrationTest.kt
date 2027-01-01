package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_TEST_BEACON_JAVA_ROOT", matches = ".+")
class PublishedItemSourceIntegrationTest {
    @Test
    fun opensTheAuthoredAssemblyWithAnIdentityOnlyProjectSnapshot() {
        val root = Path.of(System.getenv("SARGA_TEST_BEACON_JAVA_ROOT")).toRealPath()
        val workspace = WorkspaceRef("beacon-source-before-target-discovery", root.toUri(), 1)
        val project = ProjectSnapshot(workspace, SourceDialect.JAVA, emptyList(), null, emptyList())
        val sdk = SargaSdkAdapter()
        try {
            val hierarchy = success(sdk.buildHierarchy(project))
            val assembly =
                hierarchy.items.single {
                    it.kind == BuildHierarchyKind.ASSEMBLY && it.sourceType == "beaconrun.BeaconContent"
                }
            val source = success(sdk.buildItemSource(project, BuildItemSourceQuery(workspace, itemId = assembly.id)))
            val file = root.resolve("assemblies/beacon-course/src/main/sarga/beaconrun/BeaconContent.sarga")
            assertEquals(file.toUri(), source.uri)
            assertTrue(Files.readString(file).substring(source.range.start, source.range.end).contains("BeaconContent"))
        } finally {
            sdk.close(workspace)
        }
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> throw AssertionError(result.diagnostics.joinToString { it.message })
        }
}
