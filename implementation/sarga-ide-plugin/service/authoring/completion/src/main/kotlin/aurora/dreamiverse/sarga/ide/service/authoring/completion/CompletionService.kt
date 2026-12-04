package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect

class CompletionService internal constructor(private val loader: CatalogueReader) : CompletionPort {
    constructor() : this(CatalogueReader())

    private val filter = TemplateFilter()

    fun bundledCatalogues() = SourceDialect.entries.associateWith(loader::bundled)

    override fun catalogueModules(dialect: SourceDialect): Map<String, String> =
        when (val loaded = loader.bundled(dialect)) {
            is Result.Success -> loaded.value.moduleFingerprints
            is Result.Failure -> emptyMap()
        }

    override fun complete(context: SemanticContext): Result<CompletionResult> {
        val source = context.source
        if (!source.text.validOffset(context.offset) || source.version < 0) {
            return Result.Failure(listOf(catalogueDiagnostic("completion.position", "Choose a valid cursor position.")))
        }
        val symbols = context.symbols.filter { symbol ->
            val spans = (listOfNotNull(symbol.edit) + symbol.additionalEdits).map { it.span }
            val placeholdersValid = symbol.placeholders.all { range ->
                symbol.insertion.validOffset(range.start) && symbol.insertion.validOffset(range.end)
            }
            val validEdits =
                spans.all { span ->
                    span.uri == source.uri && span.revision == source.version &&
                        source.text.validOffset(span.range.start) && source.text.validOffset(span.range.end)
                }
            placeholdersValid && validEdits
        }

        val ref = loader.bundled(source.target.dialect)
        if (ref is Result.Failure) return Result.success(CompletionResult(context, symbols, ref.diagnostics))
        val catalogue = (ref as Result.Success).value
        return when (val loaded = loader.read(catalogue)) {
            is Result.Failure -> Result.success(CompletionResult(context, symbols, loaded.diagnostics))
            is Result.Success -> {
                val diagnostics = buildList {
                    addAll(context.catalogueDiagnostics)
                    if (loaded.value.isEmpty()) {
                        add(catalogueDiagnostic(
                            "catalogue.authoring-unavailable",
                            "The bundled ${catalogue.dialect.id} catalogue contains no public authoring entries.",
                        ))
                    }
                    val incompatible = context.moduleFingerprints.filter { (module, fingerprint) ->
                        catalogue.moduleFingerprints[module]?.let { it != fingerprint } == true
                    }.keys.sorted()
                    if (incompatible.isNotEmpty()) {
                        add(catalogueDiagnostic(
                            "catalogue.incompatible",
                            "Catalogue APIs differ from the selected target for ${incompatible.joinToString()}.",
                        ))
                    }
                }
                val templates = filter.applicable(catalogue, loaded.value, context)
                val suggestions = (templates + symbols).distinctBy(CompletionItem::id).sortedWith(
                    compareBy(CompletionItem::label, CompletionItem::signature, CompletionItem::id),
                )
                Result.success(CompletionResult(context, suggestions, diagnostics))
            }
        }
    }

    override fun resolve(context: SemanticContext, id: String): Result<CompletionItem> =
        when (val result = complete(context)) {
            is Result.Failure -> result
            is Result.Success -> {
                val item = result.value.items.firstOrNull { it.id == id }
                if (item != null) Result.success(item)
                else Result.Failure(listOf(catalogueDiagnostic(
                    "completion.unavailable",
                    "That suggestion is no longer available for the current cursor and target.",
                )))
            }
        }
}
