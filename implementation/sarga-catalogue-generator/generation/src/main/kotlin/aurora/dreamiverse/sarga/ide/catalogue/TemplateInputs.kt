package aurora.dreamiverse.sarga.ide.catalogue

data class TemplatePlaceholder(val index: Int, val parameter: String)

data class CompletionInsertion(
    val text: String,
    val imports: List<String>,
    val placeholders: List<TemplatePlaceholder>,
)

data class CompletionEntry(val declaration: PublicDeclaration, val insertion: CompletionInsertion)

/** Turns supported call shapes into editor snippets without evaluating authoring code. */
class TemplateInputs {
    fun entries(
        declarations: List<PublicDeclaration>,
        templates: Map<String, CompletionInsertion> = emptyMap(),
    ): List<CompletionEntry> {
        val identities = declarations.mapTo(HashSet(), PublicDeclaration::id)
        require(identities.containsAll(templates.keys)) {
            "Templates reference unknown declaration IDs: ${templates.keys - identities}"
        }
        return declarations.map { declaration ->
            CompletionEntry(declaration, templates[declaration.id] ?: insertion(declaration))
        }
    }

    private fun insertion(declaration: PublicDeclaration): CompletionInsertion {
        val imports = listOfNotNull(declaration.importPath)
        if (declaration.kind == DeclarationKind.TYPE || declaration.kind == DeclarationKind.VALUE) {
            return CompletionInsertion(declaration.invocation, imports, emptyList())
        }

        val kotlin = declaration.dialect == CatalogueDialect.KOTLIN
        val lambda = declaration.parameters.lastOrNull()?.takeIf { kotlin && it.lambdaBody && !it.hasDefault }
        val parameters = if (lambda == null) declaration.parameters else declaration.parameters.dropLast(1)
        val placeholders = mutableListOf<TemplatePlaceholder>()
        val arguments = mutableListOf<String>()
        var useNamedArguments = false
        for (parameter in parameters) {
            if (parameter.hasDefault || parameter.vararg) {
                useNamedArguments = kotlin
                continue
            }
            val placeholder = placeholder(parameter, placeholders)
            arguments += if (useNamedArguments) "${parameter.name} = $placeholder" else placeholder
        }

        val invocation = buildString {
            append(declaration.invocation)
            if (arguments.isNotEmpty() || lambda == null) {
                append(arguments.joinToString(", ", "(", ")"))
            }
            lambda?.let { append(" { ${placeholder(it, placeholders)} }") }
        }
        return CompletionInsertion(invocation, imports, placeholders)
    }

    private fun placeholder(parameter: ParameterSyntax, placeholders: MutableList<TemplatePlaceholder>): String {
        val index = placeholders.size + 1
        val name = parameter.name.trim('`')
        placeholders += TemplatePlaceholder(index, name)
        val escaped = buildString {
            name.forEach { character ->
                if (character == '\\' || character == '$' || character == '}') append('\\')
                append(character)
            }
        }
        return "\${$index:$escaped}"
    }
}
