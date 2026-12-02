package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class BundledCatalogueIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `completes the rendering workflow pipeline and resolves a versioned edit and exact import`() {
        val source = source("val workflow = pipeline", SourceDialect.KOTLIN)
        val offset = source.text.indexOf("line")
        val context = SemanticContext(source, offset, null, "PipelineDocument", emptyList(), setOf(pipeline),
            mapOf(module to fingerprint))
        val response = success(service.complete(context))
        val edit = success(service.resolve(context, pipeline))
        assertTrue(response.diagnostics.isEmpty())
        assertEquals(listOf(edit), response.items)
        assertEquals("pipeline(id, version) { block }", edit.insertion)
        assertEquals(listOf("id", "version", "block"), edit.placeholders.map { edit.insertion.substring(it.start, it.end) })
        assertEquals(listOf("$authoring.pipeline"), edit.imports)
        assertEquals(Range(source.text.indexOf("pipeline"), source.text.length), edit.edit?.span?.range)
        assertEquals(source.version, edit.edit?.span?.revision)
        val updated = context.copy(source = source.copy(version = 3, text = "val workflow = compose"), offset = 22)
        assertInstanceOf(Result.Failure::class.java, service.resolve(updated, pipeline))
    }

    @Test
    fun `offers both step overloads only for matching exports receiver and target fingerprint`() {
        val source = source("val review = pipeline(\"review\", 1) {\n    ste\n}", SourceDialect.KOTLIN)
        val context = SemanticContext(source, source.text.indexOf("ste") + 3, receiver, "PipelineDeclaredStep",
            emptyList(), setOf(stepRef, stepValue, pipeline), mapOf(module to fingerprint))
        val matches = success(service.complete(context)).items
        assertEquals(setOf(stepRef, stepValue), matches.map { it.id }.toSet())
        assertEquals(setOf("step(value)", "step(id, uses)"), matches.map { it.insertion }.toSet())
        assertTrue(matches.all { it.imports.isEmpty() })
        assertTrue(success(service.complete(context.copy(receiver = "SomeOtherBuilder"))).items.isEmpty())
        assertTrue(success(service.complete(context.copy(expectedType = "OtherType"))).items.isEmpty())
        assertTrue(success(service.complete(context.copy(accessibleExports = emptySet()))).items.isEmpty())
        val incompatible = success(service.complete(context.copy(moduleFingerprints = mapOf(module to "different"))))
        assertTrue(incompatible.items.isEmpty())
        assertEquals("catalogue.incompatible", incompatible.diagnostics.single().code)
    }

    @Test
    fun `keeps Java suggestions independent of the Kotlin entries`() {
        val source = source("new Ga", SourceDialect.JAVA)
        val symbol = CompletionItem("local.gallery", "Gallery", null, "Gallery", emptyList(), emptyList(), null, null)
        val context = SemanticContext(source, source.text.length, null, null, listOf(symbol), setOf(pipeline), mapOf(module to fingerprint))
        val response = success(service.complete(context))
        assertEquals(listOf(symbol), response.items)
        assertEquals("catalogue.authoring-unavailable", response.diagnostics.single().code)
        assertFalse(response.items.any { it.id == pipeline })
    }

    private fun source(text: String, dialect: SourceDialect): SourceSnapshot {
        val workspace = WorkspaceRef("render-workflows", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", "sarga", "rendering-graph", dialect)
        return SourceSnapshot(target, root.resolve("Workflow.sarga").toUri(), 2, text)
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    companion object {
        private val service = CompletionService()
        private const val module = ":orchestration.pipeline"
        private const val fingerprint = "1b9f13033360592ad0a0c88b865b8b8780cbffb6c8a7ee8e549573b3a6f31af2"
        private const val authoring = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring"
        private const val receiver = "$authoring.PipelineDocumentBuilder"
        private const val pipeline = "kotlin:$module:function:$authoring.pipeline:(String,Int,PipelineDocumentBuilder.()->Unit)"
        private const val stepValue = "kotlin:$module:function:$receiver.step:$receiver(PipelineStep)"
        private const val stepRef = "kotlin:$module:function:$receiver.step:$receiver(" +
            "String,PipelineStepRef,PipelineDeclaredWorkspace?,PipelineComponentSourceRef?,ConfigurationFileRequest?," +
            "LargeSequence<PipelineDeclaredStep>,LargeSequence<PipelineNamedBinding>,PipelineDeclarationValue?)"
    }
}
