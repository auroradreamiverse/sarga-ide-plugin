package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class SdkTargetCapabilitiesIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reportsNativeOperationsAndExactPrerequisitesForTheOwningLotusRingModule() {
        val project = copyLotusProject(root, "lotus-ring")
        val workspace = WorkspaceRef("lotus-ring", root.toRealPath().toUri(), 1L)
        val target =
            TargetRef(
                workspace,
                ":lotus-ring",
                "component-band",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(project.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
                moduleRoot = project.toUri(),
            )
        SargaSdkAdapter().use { adapter ->
            val selected = value(adapter.capabilities(target))
            assertTrue(
                selected.available.containsAll(
                    setOf(
                        "editor.complete",
                        "build.actions.list",
                        "run.destinations.list",
                        "runtime.inspect",
                        "receipts.open",
                    ),
                ),
            )
            assertTrue("native asset handoff" in selected.available)
            assertFalse("native asset handoff" in selected.unavailable)
            assertTrue("assets.editor.open" in selected.available)
            assertTrue("editor.edits.preview.addImports" in selected.available)
            assertTrue("storyboards.timeline.resolve" in selected.available)
            assertTrue("tests.matrices.open" in selected.available)
            assertTrue("media.handoff.plan" in selected.available)

            val actions = value(adapter.actions(target))
            assertTrue(actions.any { it.id == "compile" })
            assertTrue("local-desktop" in value(adapter.destinationOptions(RunDestinationQuery(target))).map { it.id })

            val outsideModule = value(adapter.capabilities(target.copy(module = ":", moduleRoot = null)))
            assertEquals("sdk.capability-target", outsideModule.unavailable.getValue("native build actions").code)
            assertFalse("build.actions.list" in outsideModule.available)
            assertTrue("editor.complete" in outsideModule.available)
        }
    }

    @Test
    fun returnsTheSdkPublicationActionForAnUnpublishedTestTarget() {
        val project = copyLotusProject(root, "unpublished")
        val workspace = WorkspaceRef("lotus-ring", project.toRealPath().toUri(), 1L)
        val declarations = project.resolve("sarga.project.json")
        val target =
            TargetRef(
                workspace,
                ":",
                "component-band",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(declarations),
                SourceDialect.KOTLIN,
            )
        Files.move(declarations, project.resolve("authored-project.json"))
        SargaSdkAdapter().use { adapter ->
            val testing = value(adapter.bind(target)).testing
            val result = assertInstanceOf<Result.Failure>(testing.discover(target))
            val diagnostic = result.diagnostics.single()
            assertEquals("PROJECT_DECLARATIONS_REQUIRED", diagnostic.code)
            assertEquals("missingPrerequisite", diagnostic.category)
            val action = checkNotNull(diagnostic.resolution)
            assertEquals("project.plan", action.sdkOperation)
            assertEquals("publishDeclarations", action.requiredSelection["kind"])
            assertFalse(Files.exists(declarations))
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
