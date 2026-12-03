package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class SdkCompileCatalogueIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesNativeDuplicateDiagnosticsFromEachCompileCatalogue() {
        val project = copyLotusProject(root, "lotus-catalogues")
        val band = target(project, "band")
        val ring = target(project, "lotus-m1-ring")
        val manifest = project.resolve("sarga.run.json")
        val json = ObjectMapper()
        val original = json.readTree(manifest.toFile())
        val operations = original.path("operations") as ArrayNode
        val bandRow =
            operations.single {
                it
                    .path("declaration")
                    .path("task")
                    .path("localId")
                    .asText() == "band"
            }
        val pipelines = original.path("pipelines") as ArrayNode
        val ringRow = pipelines.single { it.path("id").asText() == ":lotus-m1-ring" }

        SargaSdkAdapter().use { adapter ->
            assertTrue(value(adapter.check(compile(band))).isEmpty())
            assertTrue(value(adapter.check(compile(ring))).isEmpty())

            operations.add(bandRow)
            json.writeValue(manifest.toFile(), original)
            assertNativeFailure(adapter.check(compile(band)), "Duplicate project operation selector")
            operations.remove(operations.size() - 1)

            pipelines.add(ringRow)
            json.writeValue(manifest.toFile(), original)
            assertNativeFailure(adapter.check(compile(ring)), "Duplicate project pipeline selector")
            assertTrue(value(adapter.check(compile(band))).isEmpty())
            assertFalse(Files.exists(project.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun keepsTheNativeRegistrationForATemplateBackedPipeline() {
        val project = copyLotusProject(root, "lotus-template")
        val selected = target(project, "lotus-m1-ring")
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(selected)).pipelines
            val query = PipelineQuery(selected, ":lotus-m1-ring", null, grant(selected, "pipeline.discover"))
            val entry = value(pipelines.discover(query)).items.single()
            val ref = checkNotNull(entry.ref)
            assertTrue(entry.runnable)
            assertEquals(project.resolve("sarga.run.json").toUri(), ref.uri)
            assertEquals("pipeline-registration", ref.format)
            assertEquals(selected, ref.target)

            val request =
                PipelineRequest(selected, ref, null, emptyList(), null, grant(selected, "pipeline.inspect"), entry)
            val graph = pipelines.graph(request) as Result.Failure
            assertEquals("sdk.unsupported", graph.diagnostics.single().code)
            assertTrue(
                graph.diagnostics
                    .single()
                    .message
                    .contains("authored pipeline graph for this saved format"),
            )
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun refusesCompileValidationWhenTheNativeOperationCatalogueChangesBetweenPages() {
        val project = copyLotusProject(root, "lotus-catalogue")
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val band = target(project, "band").copy(sdk = launcher.toString())
        val manifest = project.resolve("sarga.run.json")
        val json = ObjectMapper()
        val original = json.readTree(manifest.toFile())
        val bandRow =
            original.path("operations").single {
                it
                    .path("declaration")
                    .path("task")
                    .path("localId")
                    .asText() ==
                    "band"
            }
        val edited = original.deepCopy<ObjectNode>()
        val operations = edited.putArray("operations")
        for (index in 1..INITIAL_BAND_VARIANTS) operations.add(bandVariant(bandRow as ObjectNode, index))
        json.writeValue(manifest.toFile(), edited)
        operations.add(bandVariant(bandRow as ObjectNode, INITIAL_BAND_VARIANTS + 1))
        json.writeValue(project.resolve("sarga.run.updated.json").toFile(), edited)
        Files.writeString(fault, "operation-total-changed")

        SargaSdkAdapter().use { adapter ->
            val stale = adapter.check(compile(band)) as Result.Failure
            assertEquals("sdk.compile-selection", stale.diagnostics.single().code)
            assertEquals(
                "The CLI operation catalogue changed during compile validation.",
                stale.diagnostics.single().message,
            )
            assertFalse(Files.exists(project.resolve("build/sarga/ide")))

            Files.delete(fault)
            json.writeValue(manifest.toFile(), original)
            assertTrue(value(adapter.check(compile(band))).isEmpty())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun refusesCompileValidationWhenTheRegistrationChangesWithoutChangingTheCount() {
        val project = copyLotusProject(root, "lotus-edited-catalogue")
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val selected = target(project, "band").copy(sdk = launcher.toString())
        val manifest = project.resolve("sarga.run.json")
        val json = ObjectMapper()
        val original = json.readTree(manifest.toFile())
        val band =
            original.path("operations").single {
                it
                    .path("declaration")
                    .path("task")
                    .path("localId")
                    .asText() == "band"
            } as ObjectNode
        val edited = original.deepCopy<ObjectNode>()
        val operations = edited.putArray("operations")
        for (index in 1..INITIAL_BAND_VARIANTS) {
            operations.add(bandVariant(band, index))
        }
        json.writeValue(manifest.toFile(), edited)
        operations.remove(operations.size() - 1)
        operations.add(band)
        json.writeValue(project.resolve("sarga.run.updated.json").toFile(), edited)
        Files.writeString(fault, "operation-registration-changed")

        SargaSdkAdapter().use { adapter ->
            val stale = adapter.check(compile(selected)) as Result.Failure
            assertEquals("sdk.compile-selection", stale.diagnostics.single().code)
            assertEquals(
                "The CLI project declarations changed during compile validation.",
                stale.diagnostics.single().message,
            )
            assertFalse(Files.exists(project.resolve("build/sarga/ide")))

            Files.delete(fault)
            assertTrue(value(adapter.check(compile(selected))).isEmpty())

            operations.remove(operations.size() - 1)
            operations.add(bandVariant(band, INITIAL_BAND_VARIANTS))
            json.writeValue(project.resolve("sarga.run.updated.json").toFile(), edited)
            Files.writeString(fault, "operation-registration-changed")
            val invalidated = adapter.check(compile(selected)) as Result.Failure
            assertEquals(stale.diagnostics, invalidated.diagnostics)
        }
    }

    private fun bandVariant(
        band: ObjectNode,
        index: Int,
    ): ObjectNode {
        val variant = band.deepCopy()
        val selector = variant.path("declaration").path("task") as ObjectNode
        selector.put("localId", "band-review-$index")
        return variant
    }

    private fun target(
        project: Path,
        selector: String,
    ): TargetRef {
        val workspace = WorkspaceRef("lotus-catalogue", project.toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":", selector, sdk, "lotus-catalogue-graph", SourceDialect.KOTLIN)
    }

    private fun compile(target: TargetRef) =
        BuildRequest(target, target.target, "model", "jvm", "any", null, "compile", grant(target, "compile"))

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertNativeFailure(
        result: Result<*>,
        message: String,
    ) {
        val diagnostic = (result as Result.Failure).diagnostics.single()
        assertEquals("sdk.command", diagnostic.code)
        assertTrue(diagnostic.message.contains(message), diagnostic.message)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val INITIAL_BAND_VARIANTS = 26
    }
}
