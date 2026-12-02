import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import java.io.File

/**
 * Writes the Gradle-resolved dependency coordinates and actual production classpath for one owner.
 */
class SecurityDependencyInventory {
    /**
     * Records every selected configuration, including empty scopes, and fails on unresolved dependencies.
     */
    fun write(
        output: File,
        scopes: List<Configuration>,
        classpath: Iterable<File> = emptyList(),
    ) {
        require(scopes.isNotEmpty()) { "Security inventory needs at least one Gradle scope." }
        output.mkdirs()
        val records = sortedSetOf<String>()
        val coverage = sortedSetOf<String>()
        for (scope in scopes) {
            val result = scope.incoming.resolutionResult
            val unresolved = result.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
            check(unresolved.isEmpty()) {
                "${scope.name} inventory contains unresolved dependencies: ${unresolved.joinToString {
                    it.attempted.displayName
                }}"
            }
            coverage.add(scope.name)
            for (component in result.allComponents) {
                val id = component.id as? ModuleComponentIdentifier ?: continue
                records.add("${scope.name}\t${id.group}\t${id.module}\t${id.version}")
            }
        }
        output.resolve("modules.tsv").writeText(records.joinToString("\n", postfix = "\n"))
        output.resolve("scopes.txt").writeText(coverage.joinToString("\n", postfix = "\n"))
        output
            .resolve(
                "classpath.txt",
            ).writeText(
                classpath
                    .map(File::getAbsolutePath)
                    .distinct()
                    .sorted()
                    .joinToString("\n", postfix = "\n"),
            )
    }
}
