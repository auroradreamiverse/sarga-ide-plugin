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
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiFactory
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

    fun read(module: String, path: Path, text: String): List<PublicDeclaration> {
        val file = factory.createFile(path.fileName.toString(), text)
        val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
        if (error != null) {
            throw IllegalArgumentException(
                "Cannot read Sarga authoring declarations in $path: ${error.errorDescription}",
            )
        }
        val scope = Scope(module, file.packageFqName.asString())
        return file.declarations.flatMap { read(it, scope) }
    }

    override fun close() = Disposer.dispose(disposable)

    private fun read(declaration: KtDeclaration, scope: Scope): List<PublicDeclaration> {
        if (declaration !is KtNamedDeclaration || !declaration.isPublicSyntax()) return emptyList()
        if (declaration is KtObjectDeclaration && declaration.isCompanion()) {
            return declaration.declarations.flatMap { read(it, scope.copy(access = Access.QUALIFIED)) }
        }

        val name = declaration.nameIdentifier?.text ?: return emptyList()
        val qualified = listOf(scope.namespace, name).filter(String::isNotEmpty).joinToString(".")
        val doc = declaration.docComment?.getDefaultSection()?.getContent()
        val entry = when (declaration) {
            is KtEnumEntry -> scope.symbol(qualified, name, DeclarationKind.VALUE, doc)
            is KtObjectDeclaration -> scope.type(qualified, name, DeclarationKind.VALUE, doc)
            is KtClass, is KtTypeAlias -> scope.type(qualified, name, DeclarationKind.TYPE, doc)
            is KtNamedFunction -> scope.symbol(qualified, name, DeclarationKind.FUNCTION, doc).copy(
                receiver = declaration.receiverTypeReference?.text ?: scope.receiver,
                parameters = declaration.valueParameters.map(::parameter),
                returnType = declaration.typeReference?.text,
            )
            is KtProperty -> scope.symbol(qualified, name, DeclarationKind.VALUE, doc).copy(
                receiver = declaration.receiverTypeReference?.text ?: scope.receiver,
                returnType = declaration.typeReference?.text,
            )
            else -> return emptyList()
        }

        return when (declaration) {
            is KtEnumEntry -> listOf(entry)
            is KtClassOrObject -> readType(declaration, scope, entry)
            else -> listOf(entry)
        }
    }

    private fun readType(type: KtClassOrObject, scope: Scope, entry: PublicDeclaration): List<PublicDeclaration> {
        val child = Scope(scope.module, entry.qualifiedName, Access.INSTANCE)
        val members = type.declarations.flatMap { member ->
            val owner = if (type is KtObjectDeclaration || member is KtEnumEntry) {
                child.copy(access = Access.QUALIFIED)
            } else {
                child
            }
            read(member, owner)
        }
        val properties = type.primaryConstructorParameters
            .filter { it.hasValOrVar() && it.isPublicSyntax() }
            .map { value ->
                val name = checkNotNull(value.nameIdentifier?.text)
                child.symbol("${entry.qualifiedName}.$name", name, DeclarationKind.VALUE, null).copy(
                    returnType = value.typeReference?.text,
                )
            }
        val constructors = if (type is KtClass && type.isConstructible()) {
            val inner = type.hasModifier(KtTokens.INNER_KEYWORD)
            constructors(type).map { parameters ->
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

    private fun constructors(type: KtClass): List<List<ParameterSyntax>> {
        val primary = type.primaryConstructor
        val primaryParameters = when {
            primary != null && primary.isPublicSyntax() -> listOf(primary.valueParameters)
            primary == null && type.secondaryConstructors.isEmpty() -> listOf(emptyList())
            else -> emptyList()
        }
        val secondaryParameters = type.secondaryConstructors.filter { it.isPublicSyntax() }.map { it.valueParameters }
        return (primaryParameters + secondaryParameters).map { parameters -> parameters.map(::parameter) }
    }

    private fun parameter(value: KtParameter): ParameterSyntax {
        val type = checkNotNull(value.typeReference)
        val function = type.typeElement as? KtFunctionType
        return ParameterSyntax(
            name = checkNotNull(value.nameIdentifier?.text),
            type = type.text,
            hasDefault = value.hasDefaultValue(),
            vararg = value.isVarArg,
            lambdaBody = function?.parameters?.isEmpty() == true && function.returnTypeReference?.text == "Unit",
        )
    }

    private fun KtClass.isConstructible(): Boolean =
        !isInterface() && !isEnum() && !isAnnotation() && !hasModifier(KtTokens.ABSTRACT_KEYWORD) &&
            !hasModifier(KtTokens.SEALED_KEYWORD)

    private fun KtModifierListOwner.isPublicSyntax(): Boolean =
        !hasModifier(KtTokens.PRIVATE_KEYWORD) && !hasModifier(KtTokens.PROTECTED_KEYWORD) &&
            !hasModifier(KtTokens.INTERNAL_KEYWORD) &&
            annotationEntries.none { annotation ->
                annotation.shortName?.asString() == "Deprecated" &&
                    annotation.valueArguments.any { it.getArgumentExpression()?.text?.endsWith("DeprecationLevel.HIDDEN") == true }
            }

    private enum class Access { PACKAGE, QUALIFIED, INSTANCE }

    private data class Scope(
        val module: String,
        val namespace: String,
        val access: Access = Access.PACKAGE,
    ) {
        val receiver: String? get() = namespace.takeIf { access == Access.INSTANCE }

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
