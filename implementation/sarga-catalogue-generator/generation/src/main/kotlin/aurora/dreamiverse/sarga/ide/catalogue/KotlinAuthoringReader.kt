package aurora.dreamiverse.sarga.ide.catalogue

import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTypeAlias
import java.nio.file.Path

internal class KotlinAuthoringReader : AutoCloseable {
    private val disposable = Disposer.newDisposable()
    @OptIn(CoreEnvironmentDeprecation::class, CompilerConfiguration.Internals::class, ExperimentalCompilerApi::class)
    private val environment = KotlinCoreEnvironment.createForProduction(
        disposable,
        CompilerConfiguration().apply { extensionsStorage = CompilerPluginRegistrar.ExtensionStorage() },
        EnvironmentConfigFiles.JVM_CONFIG_FILES,
    )
    private val factory = KtPsiFactory(environment.project)
    private val unitTypes = setOf("Unit", "kotlin.Unit")
    private val deprecatedAnnotations = setOf("Deprecated", "kotlin.Deprecated")
    private val hiddenLevels = setOf("DeprecationLevel.HIDDEN", "kotlin.DeprecationLevel.HIDDEN")

    fun read(module: String, path: Path, text: String): List<PublicDeclaration> {
        val file = factory.createFile(path.fileName.toString(), text)
        val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
        if (error != null) {
            throw IllegalArgumentException(
                "Cannot read Sarga authoring declarations in $path: ${error.errorDescription}",
            )
        }
        // The parser has validated the required names and type tokens before extraction.
        val importPaths = file.importDirectives.mapNotNull(KtImportDirective::getImportPath)
        val imports =
            importPaths
                .asSequence()
                .mapNotNull { path -> path.importedName?.let { it.asString() to path.fqName.asString() } }
                .toMap()
        val aliases = importPaths.mapNotNull { it.alias?.asString() }.toSet()
        val scope = Scope(module, file.packageFqName.asString(), imports, aliases)
        return file.declarations.flatMap { read(it, scope) }
    }

    override fun close() = Disposer.dispose(disposable)

    private fun read(declaration: KtDeclaration, scope: Scope): List<PublicDeclaration> {
        if (!declaration.isPublicSyntax(scope)) return emptyList()
        if (declaration is KtObjectDeclaration && declaration.isCompanion()) {
            return declaration.declarations.flatMap { read(it, scope.copy(access = Access.QUALIFIED)) }
        }

        val kind = exportedKind(declaration) ?: return emptyList()
        val name = (declaration as KtNamedDeclaration).nameIdentifier?.text ?: return emptyList()
        val qualified = listOf(scope.namespace, name).filter(String::isNotEmpty).joinToString(".")
        val doc = declaration.docComment?.getDefaultSection()?.getContent()
        val entry =
            when (declaration) {
                is KtCallableDeclaration -> {
                    scope.symbol(qualified, name, kind, doc).copy(
                        receiver =
                            declaration.receiverTypeReference?.text?.let(scope::expandReceiverAlias) ?: scope.receiver,
                        parameters = declaration.valueParameters.map { parameter(it, scope) },
                        returnType = declaration.typeReference?.text,
                    )
                }

                is KtEnumEntry -> {
                    scope.symbol(qualified, name, kind, doc)
                }

                else -> {
                    scope.type(qualified, name, kind, doc)
                }
            }

        return when (declaration) {
            is KtEnumEntry -> listOf(entry)
            is KtClassOrObject -> readType(declaration, scope, entry)
            else -> listOf(entry)
        }
    }

    private fun exportedKind(declaration: KtDeclaration): DeclarationKind? =
        when (declaration) {
            is KtEnumEntry, is KtObjectDeclaration, is KtProperty -> DeclarationKind.VALUE
            is KtClass, is KtTypeAlias -> DeclarationKind.TYPE
            is KtNamedFunction -> DeclarationKind.FUNCTION
            else -> null
        }

    private fun readType(type: KtClassOrObject, scope: Scope, entry: PublicDeclaration): List<PublicDeclaration> {
        val child = scope.copy(namespace = entry.qualifiedName, access = Access.INSTANCE)
        val members = type.declarations.flatMap { member ->
            val owner = if (type is KtObjectDeclaration || member is KtEnumEntry) {
                child.copy(access = Access.QUALIFIED)
            } else {
                child
            }
            read(member, owner)
        }
        val properties = type.primaryConstructorParameters
            .filter { it.hasValOrVar() && it.isPublicSyntax(scope) }
            .map { value ->
                val syntax = parameter(value, scope)
                child.symbol("${entry.qualifiedName}.${syntax.name}", syntax.name, DeclarationKind.VALUE, null).copy(
                    returnType = syntax.type,
                )
            }
        val constructors = if (type is KtClass && type.isConstructible()) {
            val inner = type.hasModifier(KtTokens.INNER_KEYWORD)
            constructors(type, scope).map { parameters ->
                entry.copy(
                    kind = DeclarationKind.CONSTRUCTOR,
                    importPath = entry.importPath.takeUnless { inner },
                    receiver = scope.receiver.takeIf { inner },
                    parameters = parameters,
                    returnType = entry.qualifiedName,
                )
            }
        } else {
            emptyList()
        }
        return listOf(entry) + constructors + properties + members
    }

    private fun constructors(
        type: KtClass,
        scope: Scope,
    ): List<List<ParameterSyntax>> {
        val primary = type.primaryConstructor
        val primaryParameters = when {
            primary != null && primary.isPublicSyntax(scope) -> listOf(primary.valueParameters)
            primary == null && type.secondaryConstructors.isEmpty() -> listOf(emptyList())
            else -> emptyList()
        }
        val secondaryParameters =
            type.secondaryConstructors
                .filter { it.isPublicSyntax(scope) }
                .map { it.valueParameters }
        return (primaryParameters + secondaryParameters).map { parameters ->
            parameters.map { parameter(it, scope) }
        }
    }

    private fun parameter(
        value: KtParameter,
        scope: Scope,
    ): ParameterSyntax {
        val type =
            requireNotNull(value.typeReference) {
                "Sarga authoring parameter '${value.name}' needs a type in ${value.containingFile.name}."
            }
        val function = type.typeElement as? KtFunctionType
        return ParameterSyntax(
            name = value.nameIdentifier!!.text,
            type = type.text,
            hasDefault = value.hasDefaultValue(),
            vararg = value.isVarArg,
            lambdaBody =
                function != null &&
                    function.parameters.isEmpty() &&
                    scope.expandImport(function.returnTypeReference!!.text) in unitTypes,
        )
    }

    private fun KtClass.isConstructible(): Boolean =
        !isInterface() && !isEnum() && !isAnnotation() && !hasModifier(KtTokens.ABSTRACT_KEYWORD) &&
            !hasModifier(KtTokens.SEALED_KEYWORD)

    private fun KtModifierListOwner.isPublicSyntax(scope: Scope): Boolean =
        !hasModifier(KtTokens.PRIVATE_KEYWORD) && !hasModifier(KtTokens.PROTECTED_KEYWORD) &&
            !hasModifier(KtTokens.INTERNAL_KEYWORD) &&
            annotationEntries.none { annotation ->
                scope.expandImport(annotation.typeReference!!.text) in deprecatedAnnotations &&
                    annotation.valueArguments
                        .asSequence()
                        .mapNotNull { it.getArgumentExpression() }
                        .any { scope.expandImport(KtPsiUtil.safeDeparenthesize(it).text) in hiddenLevels }
            }

    private enum class Access { PACKAGE, QUALIFIED, INSTANCE }

    private data class Scope(
        val module: String,
        val namespace: String,
        val imports: Map<String, String>,
        val aliases: Set<String>,
        val access: Access = Access.PACKAGE,
    ) {
        val receiver: String? get() = namespace.takeIf { access == Access.INSTANCE }

        fun expandImport(reference: String): String {
            val head = reference.substringBefore('.')
            return imports.getOrDefault(head, head) + reference.removePrefix(head)
        }

        fun expandReceiverAlias(reference: String): String {
            val head = reference.takeWhile { it.isLetterOrDigit() || it == '_' }
            return if (head in aliases) imports.getValue(head) + reference.removePrefix(head) else reference
        }

        fun type(qualified: String, name: String, kind: DeclarationKind, doc: String?) = PublicDeclaration(
            module, CatalogueDialect.KOTLIN, qualified, kind, name,
            qualified.takeIf { namespace.isNotEmpty() }, null, documentation = doc,
        )

        fun symbol(qualified: String, name: String, kind: DeclarationKind, doc: String?): PublicDeclaration {
            val importPath = when (access) {
                Access.PACKAGE -> qualified.takeIf { namespace.isNotEmpty() }
                Access.QUALIFIED -> namespace.takeIf { '.' in it }
                Access.INSTANCE -> null
            }
            val invocation = if (access == Access.QUALIFIED) "${namespace.substringAfterLast('.')}.$name" else name
            return PublicDeclaration(
                module, CatalogueDialect.KOTLIN, qualified, kind, invocation, importPath, receiver,
                documentation = doc,
            )
        }
    }
}
