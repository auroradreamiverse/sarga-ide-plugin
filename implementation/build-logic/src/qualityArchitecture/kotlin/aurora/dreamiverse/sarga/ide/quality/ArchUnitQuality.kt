package aurora.dreamiverse.sarga.ide.quality

import com.tngtech.archunit.ArchConfiguration
import com.tngtech.archunit.core.importer.ClassFileImporter

internal class ArchUnitQuality(
    private val scope: ArchitectureScope,
) {
    fun check(): List<String> =
        buildList {
            ArchConfiguration.get().setResolveMissingDependenciesFromClassPath(false)
            val bytecode = scope.modules.flatMap { it.bytecode }
            check(bytecode.isNotEmpty()) { "ArchUnit needs compiled production classes." }
            val classes = ClassFileImporter().importPaths(bytecode)
            check(!classes.isEmpty()) { "ArchUnit did not load owned production classes." }
            val imported = mutableSetOf<ModuleOwner>()
            for (compiled in classes) {
                val owner =
                    checkNotNull(scope.owner(compiled.name)) { "No module owns compiled class ${compiled.name}." }
                imported.add(owner)
                for (dependency in compiled.directDependenciesFromSelf) {
                    if (scope.denied(owner, dependency.targetClass.name)) add(dependency.description)
                }
            }
            check(imported == scope.modules.toSet()) {
                "ArchUnit did not analyze modules: ${(scope.modules.toSet() - imported).map { it.namespace }}"
            }
        }
}
