package aurora.dreamiverse.sarga.ide.catalogue

import com.sun.source.tree.ClassTree
import com.sun.source.tree.MethodTree
import com.sun.source.tree.Tree
import com.sun.source.tree.VariableTree
import com.sun.source.util.JavacTask
import java.net.URI
import java.nio.file.Path
import javax.lang.model.element.Modifier
import javax.tools.Diagnostic
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.ToolProvider

internal object JavaAuthoringReader {
    fun read(
        module: String,
        files: Map<Path, String>,
    ): List<PublicDeclaration> {
        if (files.isEmpty()) return emptyList()
        val compiler =
            checkNotNull(ToolProvider.getSystemJavaCompiler()) { "Java catalogue generation requires a JDK." }
        val diagnostics = DiagnosticCollector<JavaFileObject>()

        return compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { manager ->
            val inputs = files.map { (path, text) -> Source(path, text) }
            val task = compiler.getTask(null, manager, diagnostics, listOf("-proc:none"), null, inputs) as JavacTask
            val units = task.parse().toList()
            val errors = diagnostics.diagnostics.groupBy { it.kind }[Diagnostic.Kind.ERROR].orEmpty()
            require(errors.isEmpty()) { "Cannot read Sarga Java declarations:\n${errors.joinToString("\n")}" }
            units.flatMap { unit ->
                val packageName = unit.packageName?.toString().orEmpty()
                val scope = Scope(module, packageName, packageName.isNotEmpty())
                unit.typeDecls.filterIsInstance<ClassTree>().flatMap { readType(it, scope) }
            }
        }
    }

    private fun implicitRecordMembers(
        type: ClassTree,
        entry: PublicDeclaration,
        declared: List<PublicDeclaration>,
    ): List<PublicDeclaration> {
        if (type.kind != Tree.Kind.RECORD) return emptyList()
        // Javac's parsed tree stores record header components as instance fields. Record bodies can
        // only declare static fields, so no attribution of method bodies or dependency types is needed.
        val components = type.members.filterIsInstance<VariableTree>()
            .filter { Modifier.STATIC !in it.modifiers.flags }.map(::parameter)
        val canonical = entry.copy(
            kind = DeclarationKind.CONSTRUCTOR,
            invocation = "new ${entry.invocation}",
            parameters = components,
            returnType = entry.qualifiedName,
        )
        val accessors = components.map { component ->
            entry.copy(
                qualifiedName = "${entry.qualifiedName}.${component.name}",
                kind = DeclarationKind.FUNCTION,
                invocation = component.name,
                importPath = null,
                receiver = entry.qualifiedName,
                returnType = component.type,
            )
        }
        val declaredIds = declared.mapTo(HashSet(), PublicDeclaration::id)
        return (listOf(canonical) + accessors).filterNot { it.id in declaredIds }
    }

    private fun readType(type: ClassTree, scope: Scope): List<PublicDeclaration> {
        if (!isPublic(type.modifiers.flags, scope)) return emptyList()
        val name = type.simpleName.toString()
        val qualified = listOf(scope.namespace, name).filter(String::isNotEmpty).joinToString(".")
        val typeName = if (scope.hasPackage) name else qualified
        val typeEntry =
            PublicDeclaration(
                scope.module,
                CatalogueDialect.JAVA,
                qualified,
                DeclarationKind.TYPE,
                typeName,
                qualified.takeIf { scope.hasPackage },
                null,
            )
        val interfaceType = type.kind == Tree.Kind.INTERFACE || type.kind == Tree.Kind.ANNOTATION_TYPE
        val owner = Scope(scope.module, qualified, scope.hasPackage, typeName, interfaceType)
        val constructorSyntax = constructors(type, scope, owner, typeEntry)
        val memberSyntax = type.members.flatMap { member ->
            when (member) {
                is ClassTree -> readType(member, owner)
                is MethodTree -> if (member.returnType == null || !isPublic(member.modifiers.flags, owner)) emptyList()
                else listOf(owner.member(member.name.toString(), DeclarationKind.FUNCTION, member.modifiers.flags).copy(
                    parameters = member.parameters.map(::parameter),
                    returnType = member.returnType.toString(),
                ))
                is VariableTree -> if (!isPublic(member.modifiers.flags, owner)) emptyList()
                else listOf(owner.member(member.name.toString(), DeclarationKind.VALUE, member.modifiers.flags).copy(
                    returnType = member.type.toString(),
                ))
                else -> emptyList()
            }
        }
        val declared = constructorSyntax + memberSyntax
        return listOf(typeEntry) + declared + implicitRecordMembers(type, typeEntry, declared)
    }

    private fun constructors(
        type: ClassTree,
        scope: Scope,
        owner: Scope,
        entry: PublicDeclaration,
    ): List<PublicDeclaration> {
        val flags = type.modifiers.flags
        if (owner.interfaceType || type.kind == Tree.Kind.ENUM || Modifier.ABSTRACT in flags) return emptyList()

        val instanceNested =
            type.kind == Tree.Kind.CLASS && scope.ownerReference != null &&
                !scope.interfaceType && Modifier.STATIC !in flags
        val typeName = if (instanceNested) type.simpleName.toString() else entry.invocation
        val construction =
            entry.copy(
                kind = DeclarationKind.CONSTRUCTOR,
                invocation = "new $typeName",
                importPath = entry.importPath.takeUnless { instanceNested },
                receiver = scope.namespace.takeIf { instanceNested },
                returnType = entry.qualifiedName,
            )
        val declared = type.members.filterIsInstance<MethodTree>().filter { it.returnType == null }
        return if (declared.isEmpty() && type.kind == Tree.Kind.CLASS) {
            listOf(construction)
        } else {
            declared
                .filter { isPublic(it.modifiers.flags, owner) }
                .map { construction.copy(parameters = it.parameters.map(::parameter)) }
        }
    }

    private fun isPublic(flags: Set<Modifier>, scope: Scope): Boolean =
        Modifier.PUBLIC in flags || scope.interfaceType && Modifier.PRIVATE !in flags

    private fun parameter(value: VariableTree): ParameterSyntax {
        val name = value.name.toString()
        val vararg = value.toString().substringBeforeLast(" $name").endsWith("...")
        return ParameterSyntax(name, value.type.toString(), vararg = vararg)
    }

    private data class Scope(
        val module: String,
        val namespace: String,
        val hasPackage: Boolean,
        val ownerReference: String? = null,
        val interfaceType: Boolean = false,
    ) {
        fun member(name: String, kind: DeclarationKind, flags: Set<Modifier>): PublicDeclaration {
            val static = Modifier.STATIC in flags || interfaceType && kind == DeclarationKind.VALUE
            val importPath = namespace.takeIf { static && hasPackage }
            val invocation = if (static) "$ownerReference.$name" else name
            return PublicDeclaration(
                module, CatalogueDialect.JAVA, "$namespace.$name", kind, invocation, importPath,
                namespace.takeUnless { static },
            )
        }
    }

    private class Source(path: Path, private val text: String) :
        SimpleJavaFileObject(URI("memory", null, "/${path.toString().replace('\\', '/')}", null), JavaFileObject.Kind.SOURCE) {
        override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = text
    }
}
