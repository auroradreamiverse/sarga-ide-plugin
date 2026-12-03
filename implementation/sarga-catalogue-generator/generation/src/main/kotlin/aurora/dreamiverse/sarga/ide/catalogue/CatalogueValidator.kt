package aurora.dreamiverse.sarga.ide.catalogue

import java.time.Duration

data class DialectCatalogue(
    val dialect: CatalogueDialect,
    val entries: List<CompletionEntry>,
    val highlighting: HighlightingGrammar,
)

/** Validates completion contents and runs the same TextMate tokenizer used for highlighting. */
class CatalogueValidator internal constructor(
    private val highlightingTimeout: Duration,
) {
    constructor() : this(Duration.ofSeconds(2))

    private val snippetPlaceholder = Regex("""\$\{([1-9][0-9]*):((?:\\.|[^\\}])*)}""")
    private val snippetEscape = Regex("""\\([\\$}])""")

    fun validate(catalogue: DialectCatalogue, declarations: List<PublicDeclaration>) {
        val dialectDeclarations = declarations.filter { it.dialect == catalogue.dialect }
        val exports = dialectDeclarations.associateBy(PublicDeclaration::id)
        require(exports.size == dialectDeclarations.size) {
            val duplicates = dialectDeclarations.groupingBy(PublicDeclaration::id).eachCount().filterValues { it > 1 }
            "Repeated public declaration identities in ${catalogue.dialect.id}: ${duplicates.keys.take(10)}"
        }
        val allowedImports = dialectDeclarations.mapNotNullTo(HashSet(), PublicDeclaration::importPath)
        val seen = HashSet<String>()
        for (entry in catalogue.entries) {
            val id = entry.declaration.id
            require(seen.add(id)) { "Duplicate catalogue entry: $id" }
            require(exports[id] == entry.declaration) { "Catalogue entry does not match an admitted declaration: $id" }
            validateInsertion(entry, allowedImports)
        }
        require(seen == exports.keys) {
            "Missing ${catalogue.dialect.id} catalogue entries for: ${(exports.keys - seen).take(10)}"
        }
        validateHighlighting(catalogue)
    }

    private fun validateInsertion(entry: CompletionEntry, allowedImports: Set<String>) {
        val (declaration, insertion) = entry
        val id = declaration.id
        val requiredImport = declaration.importPath
        require(insertion.imports.distinct() == insertion.imports && insertion.imports.all { it in allowedImports } &&
            (requiredImport == null || requiredImport in insertion.imports)) {
            "Catalogue entry has missing, duplicate or unadmitted imports: $id"
        }

        val invocation = declaration.invocation
        val validShape = when (declaration.kind) {
            DeclarationKind.TYPE, DeclarationKind.VALUE -> insertion.text == invocation
            DeclarationKind.FUNCTION, DeclarationKind.CONSTRUCTOR ->
                insertion.text.startsWith("$invocation(") ||
                    declaration.dialect == CatalogueDialect.KOTLIN && insertion.text.startsWith("$invocation {")
        }
        require(validShape) { "Catalogue insertion does not match the invocation form: $id" }

        val actual = snippetPlaceholder.findAll(insertion.text).map { match ->
            val index = match.groupValues[1].toInt()
            val name = snippetEscape.replace(match.groupValues[2]) { it.groupValues[1] }
            TemplatePlaceholder(index, name)
        }.toList()
        val parameterNames = declaration.parameters.mapTo(HashSet()) { it.name.trim('`') }
        require(actual == insertion.placeholders && actual.map { it.index } == (1..actual.size).toList() &&
            actual.all { it.parameter in parameterNames }) {
            "Catalogue placeholders do not match the declaration's arguments: $id"
        }
    }

    private fun validateHighlighting(catalogue: DialectCatalogue) {
        val dialect = catalogue.dialect.id
        val grammar = loadTextMateGrammar(catalogue.highlighting.payload)
        require(grammar.scopeName == "source.sarga.$dialect") { "Highlighting grammar has the wrong $dialect scope." }

        val source = when (catalogue.dialect) {
            CatalogueDialect.KOTLIN -> "val workflow = pipeline(\"example.review\", 1) { // review workflow"
            CatalogueDialect.JAVA -> "String message = \"Review workflow\"; // review workflow"
        }
        val line = grammar.tokenizeLine(source, null, highlightingTimeout)
        require(!line.isStoppedEarly) { "Timed out tokenizing representative $dialect source." }
        val scopes = line.tokens.flatMap { it.scopes }
        require(
            scopes.any { it.startsWith("string.") } && scopes.any { it.startsWith("comment.") },
        ) {
            "The $dialect TextMate grammar cannot tokenize representative source."
        }
    }
}
