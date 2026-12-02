package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.authoring.analysis.AnalysisService
import aurora.dreamiverse.sarga.ide.service.authoring.completion.CompletionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class CompletionFlowTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `resolves the bundled pipeline against the active source revision`() {
        SargaSdkAdapter().use { sdk ->
            val analysis = analysis(sdk)
            val client = CompletionFlow(analysis, CompletionService())
            val source = source(SourceDialect.KOTLIN, 1, "val workflow = pip")
            analysis.update(source)
            val cursor = source.text.length
            val items = success(client.suggest(source, cursor))
            assertEquals(source, items.context.source)
            val choice = items.items.single()
            assertEquals("pipeline(id, version) { block }", choice.insertion)
            assertEquals(listOf("$AUTHORING.pipeline"), choice.imports)
            assertEquals(source.version, choice.edit?.span?.revision)
            assertEquals(choice, success(client.resolve(source, cursor, choice.id)))

            val current = source.copy(version = 3, text = "val workflow = compose")
            analysis.update(current)
            val stale = client.resolve(source, cursor, choice.id) as Result.Failure
            assertEquals("analysis.stale", stale.diagnostics.single().code)
        }
    }

    @Test
    fun `uses only the selected Java dialect even when a Kotlin export is present in the context`() {
        SargaSdkAdapter().use { sdk ->
            val analysis = analysis(sdk)
            val client = CompletionFlow(analysis, CompletionService())
            val java = source(SourceDialect.JAVA, 2, "new Ga")
            analysis.update(java)
            val result = success(client.suggest(java, java.text.length))
            assertEquals(listOf("Gallery"), result.items.map { it.label })
            assertTrue(result.diagnostics.any { it.code == "catalogue.authoring-unavailable" })
        }
    }

    private fun analysis(sdk: SargaSdkAdapter): AnalysisService =
        AnalysisService(object : SdkLanguageAccess by sdk {
            // Supply the published cursor-context contract because the installed CLI has no cursor-context operation.
            override fun symbols(source: SourceSnapshot, offset: Int): Result<SemanticContext> {
                val symbols = if (source.target.dialect == SourceDialect.JAVA) listOf(
                    CompletionItem("local.gallery", "Gallery", null, "Gallery", emptyList(), emptyList(), null, null),
                ) else emptyList()
                return Result.success(SemanticContext(
                    source, offset, null, null, symbols, setOf(PIPELINE), mapOf(MODULE to FINGERPRINT),
                ))
            }
        })

    private fun source(dialect: SourceDialect, revision: Long, text: String): SourceSnapshot {
        val target = TargetRef(WorkspaceRef("review", root.toUri(), revision), ":", "main", "sarga", "graph", dialect)
        return SourceSnapshot(target, root.resolve("Workflow.sarga").toUri(), 2, text)
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    private companion object {
        const val AUTHORING = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring"
        const val MODULE = ":orchestration.pipeline"
        const val FINGERPRINT = "1b9f13033360592ad0a0c88b865b8b8780cbffb6c8a7ee8e549573b3a6f31af2"
        const val PIPELINE = "kotlin:$MODULE:function:$AUTHORING.pipeline:(String,Int,PipelineDocumentBuilder.()->Unit)"
    }
}
