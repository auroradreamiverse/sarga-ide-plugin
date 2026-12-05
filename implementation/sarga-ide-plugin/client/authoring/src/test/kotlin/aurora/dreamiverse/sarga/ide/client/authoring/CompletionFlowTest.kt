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
import com.fasterxml.jackson.databind.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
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
            assertEquals(SourceDialect.JAVA, result.context.source.target.dialect)
        }
    }

    private fun analysis(sdk: SargaSdkAdapter): AnalysisService =
        AnalysisService(object : SdkLanguageAccess by sdk {
            // The SDK does not yet publish independent export pins for these catalogue template cases.
            override fun symbols(
                source: SourceSnapshot,
                offset: Int,
                catalogueModules: Map<String, String>,
            ): Result<SemanticContext> {
                val symbols = if (source.target.dialect == SourceDialect.JAVA) listOf(
                    CompletionItem("local.gallery", "Gallery", null, "Gallery", emptyList(), emptyList(), null, null),
                ) else emptyList()
                val exports = mapOf(MODULE to pipelineFingerprint)
                return Result.success(SemanticContext(source, offset, null, null, symbols, setOf(PIPELINE), exports))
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
        const val PIPELINE = "kotlin:$MODULE:function:$AUTHORING.pipeline:(String,Int,PipelineDocumentBuilder.()->Unit)"
        val pipelineFingerprint: String by lazy {
            val resource =
                checkNotNull(CompletionService::class.java.getResourceAsStream("/catalogue/catalogue-kotlin.json"))
            resource.use {
                val catalogue = JsonMapper.builder().build().readTree(it)
                val modules = catalogue.path("completion").path("modules")
                val module = modules.single { row -> row.path("id").asText() == MODULE }
                checkNotNull(module.path("exportFingerprint").textValue())
            }
        }
    }
}
