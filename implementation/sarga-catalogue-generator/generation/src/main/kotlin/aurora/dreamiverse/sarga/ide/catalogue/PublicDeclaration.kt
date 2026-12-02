package aurora.dreamiverse.sarga.ide.catalogue

enum class CatalogueDialect(val id: String) {
    KOTLIN("kotlin"),
    JAVA("java"),
}

enum class DeclarationKind {
    TYPE,
    CONSTRUCTOR,
    FUNCTION,
    VALUE,
}

data class ParameterSyntax(
    val name: String,
    val type: String,
    val hasDefault: Boolean = false,
    val vararg: Boolean = false,
    val lambdaBody: Boolean = false,
)

data class PublicDeclaration(
    val module: String,
    val dialect: CatalogueDialect,
    val qualifiedName: String,
    val kind: DeclarationKind,
    val invocation: String,
    val importPath: String?,
    val receiver: String?,
    val parameters: List<ParameterSyntax> = emptyList(),
    val returnType: String? = null,
    val documentation: String? = null,
) {
    val id: String
        get() {
            val arguments = parameters.joinToString(",") { parameter ->
                val type = parameter.type.replace(Regex("\\s+"), "")
                if (parameter.vararg) "vararg:$type" else type
            }
            return "${dialect.id}:$module:${kind.name.lowercase()}:$qualifiedName:${receiver.orEmpty()}($arguments)"
        }
}
