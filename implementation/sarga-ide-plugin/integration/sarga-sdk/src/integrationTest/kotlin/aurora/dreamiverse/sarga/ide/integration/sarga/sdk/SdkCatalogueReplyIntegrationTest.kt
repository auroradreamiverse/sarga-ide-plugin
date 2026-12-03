package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkCatalogueReplyIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesIncompleteModuleDiscoveryAndCanBindAfterReceivingACompleteCatalogue() {
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val work = Files.createDirectory(root.resolve("review")).toRealPath()
        val workspace = WorkspaceRef("review", work.toUri(), 1L)
        val target = TargetRef(workspace, ":", "main", launcher.toString(), "review-graph", SourceDialect.KOTLIN)
        val sessions = SdkBindings()
        val cases =
            mapOf(
                "missing-command" to "did not report its command catalogue",
                "missing-version-command" to "did not report its command catalogue",
                "module-nonobject-document" to "Invalid page 1 from the Sarga module catalogue",
                "module-missing-total" to "Invalid page 1 from the Sarga module catalogue",
                "module-nonarray-rows" to "Invalid page 1 from the Sarga module catalogue",
                "module-wrong-row-count" to "Invalid page 1 from the Sarga module catalogue",
                "module-negative-total" to "Invalid page 1 from the Sarga module catalogue",
                "module-out-of-range-total" to "Invalid page 1 from the Sarga module catalogue",
                "module-out-of-range-page-count" to "Invalid page 1 from the Sarga module catalogue",
                "module-out-of-range-page-number" to "Invalid page 1 from the Sarga module catalogue",
                "module-trailing-document" to "Invalid page 1 from the Sarga module catalogue",
                "module-wrong-page" to "Invalid page 2 from the Sarga module catalogue",
                "module-total-changed" to "module catalogue changed during discovery",
                "module-missing-id" to "Invalid or duplicate Sarga module ID",
                "module-blank-id" to "Invalid or duplicate Sarga module ID",
                "module-duplicate-id" to "Invalid or duplicate Sarga module ID",
            )
        SargaSdkAdapter(sessions).use { adapter ->
            for ((mode, message) in cases) {
                Files.writeString(fault, mode)
                assertFailure(adapter.bind(target), "sdk.connection", message)
                assertTrue(sessions.pinnedSdk.isEmpty())
            }

            Files.delete(fault)
            val providers = value(adapter.bind(target))
            val capabilities = value(providers.project.capabilities(target))
            assertTrue("modules list" in capabilities.available)
            assertTrue(capabilities.available.any { it.startsWith("sarga.") })
            assertEquals(setOf(workspace to launcher.toString()), sessions.pinnedSdk.keys)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun reportsInvalidPipelineAndOperationPagesWithoutCachingThem() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val target = project.initialize().copy(sdk = launcher.toString(), target = "acting-preview")
        registerPreview(project.root)

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
            Files.writeString(fault, "pipeline-missing-count")
            assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", "invalid pipeline catalogue page")
            Files.writeString(fault, "pipeline-missing-name")
            assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", "catalogue row lacks name")
            Files.writeString(fault, "pipeline-trailing-document")
            assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", "invalid pipeline catalogue page")
            Files.writeString(fault, "pipeline-text-run-status")
            assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", "lacks a runnable status")
            Files.writeString(fault, "pipeline-text-project-version")
            assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", "lacks a valid version")
            Files.writeString(fault, "pipeline-zero-project-version")
            assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", "lacks a valid version")

            val build =
                BuildRequest(target, target.target, "pipeline", "jvm", "any", null, "compile", grant(target, "compile"))
            Files.writeString(fault, "operation-wrong-size")
            assertFailure(providers.build.check(build), "sdk.compile-selection", "invalid operation catalogue page")

            Files.delete(fault)
            val recovered = value(providers.pipelines.discover(query)).items.single()
            assertEquals(":acting-preview", recovered.id)
            assertTrue(value(providers.build.check(build)).isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun validatesTheExactSelectionWithTheSearchCapabilitiesReportedByTheSdk() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val target = project.initialize().copy(sdk = launcher.toString(), target = "acting-preview")
        registerPreview(project.root)
        val build =
            BuildRequest(target, target.target, "pipeline", "jvm", "any", null, "compile", grant(target, "compile"))

        SargaSdkAdapter().use { adapter ->
            Files.writeString(fault, "missing-search-commands")
            assertFailure(adapter.check(build), "sdk.unsupported", "validation of the requested compile selection")
            adapter.close(target.workspace)

            Files.writeString(fault, "missing-pipeline-search")
            assertFailure(adapter.check(build), "sdk.compile-selection", "Select a runnable operation or pipeline")
            adapter.close(target.workspace)

            Files.writeString(fault, "missing-operation-search")
            assertTrue(value(adapter.check(build)).isEmpty())
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    private fun registerPreview(project: Path) {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        Files.copy(reference.resolve("examples/blender/acting/pipelines/preview.yaml"), project.resolve("preview.yaml"))
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"preview.yaml"}]}""",
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertFailure(
        result: Result<*>,
        code: String,
        message: String,
    ) {
        val diagnostic =
            assertInstanceOf(
                Result.Failure::class.java,
                result,
                "Expected $code with $message",
            ).diagnostics.single()
        assertEquals(code, diagnostic.code)
        assertTrue(diagnostic.message.contains(message), diagnostic.message)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
