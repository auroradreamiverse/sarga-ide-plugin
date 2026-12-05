package aurora.dreamiverse.sarga.ide.catalogue

/** Shares repeated catalogue values across completion rows. Indices are local to the dialect file. */
internal class CompletionTable {
    private val strings = Values<String>()
    private val parameters = Values<List<List<Any?>>>()
    private val imports = Values<List<Int?>>()
    private val placeholders = Values<List<List<Any>>>()

    fun entry(entry: CompletionEntry): List<Any?> {
        val (declaration, insertion) = entry
        val owner = declaration.qualifiedName.substringBeforeLast('.', "")
        val name = declaration.qualifiedName.substringAfterLast('.')
        return listOf(
            strings.index(owner.takeIf(String::isNotEmpty)),
            name,
            declaration.kind.name.lowercase(),
            declaration.invocation.takeUnless { it == name },
            parameters.index(declaration.parameters.map { parameter ->
                val flags = (if (parameter.hasDefault) 1 else 0) + (if (parameter.vararg) 2 else 0)
                listOf(parameter.name, strings.index(parameter.type), flags)
            }.takeIf(List<*>::isNotEmpty)),
            strings.index(declaration.returnType),
            strings.index(insertion.text.takeUnless { it == declaration.invocation }),
            imports.index(insertion.imports.map(strings::index).takeIf(List<*>::isNotEmpty)),
            placeholders.index(insertion.placeholders.map { listOf(it.index, it.parameter) }.takeIf(List<*>::isNotEmpty)),
            strings.index(declaration.receiver),
            strings.index(declaration.documentation),
        )
    }

    fun document(modules: List<Any>): Map<String, Any> = mapOf(
        "columns" to listOf(
            "owner", "name", "kind", "label", "parameters", "returnType", "insertion",
            "imports", "placeholders", "receiver", "documentation",
        ),
        "strings" to strings.values(),
        "parameters" to parameters.values(),
        "imports" to imports.values(),
        "placeholders" to placeholders.values(),
        "modules" to modules,
    )

    private class Values<T : Any> {
        private val indices = LinkedHashMap<T, Int>()

        fun index(value: T?): Int? = value?.let { indices.getOrPut(it) { indices.size } }

        fun values(): List<T> = indices.keys.toList()
    }
}
