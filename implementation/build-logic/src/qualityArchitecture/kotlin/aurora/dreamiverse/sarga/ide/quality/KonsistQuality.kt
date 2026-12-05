package aurora.dreamiverse.sarga.ide.quality

import com.lemonappdev.konsist.api.Konsist
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.walk

internal class KonsistQuality(
    private val scope: ArchitectureScope,
    private val root: Path,
) {
    @OptIn(ExperimentalPathApi::class)
    fun check(): List<String> =
        buildList {
            val modulesBySource = scope.modules.associateBy { it.sources }
            val roots = modulesBySource.keys.filter(Path::isDirectory)
            val expected =
                roots
                    .flatMap { folder ->
                        folder
                            .walk()
                            .filter {
                                it.isRegularFile() &&
                                    it.toString().endsWith(".kt")
                            }.toList()
                    }.toMutableSet()
            check(expected.isNotEmpty()) { "Konsist needs owned Kotlin production sources." }
            val files = Konsist.scopeFromExternalDirectories(roots.map(Path::toString)).files
            for (file in files) {
                val source = Path.of(file.path).toAbsolutePath().normalize()
                val owner =
                    roots.firstNotNullOfOrNull { prefix ->
                        modulesBySource[prefix].takeIf { source.startsWith(prefix) }
                    }
                        ?: continue
                check(expected.remove(source)) { "Konsist included an unexpected or duplicate source $source." }
                val packageName = file.packagee?.name.orEmpty()
                val directoryPackage =
                    owner.sources
                        .relativize(
                            source.parent,
                        ).toString()
                        .replace(java.io.File.separatorChar, '.')
                if (!owner.owns(packageName) || directoryPackage != packageName) {
                    add("${root.relativize(source)} must declare package $directoryPackage in ${owner.namespace}.")
                }
                for (imported in file.imports) {
                    if (scope.denied(owner, imported.name)) {
                        add("${root.relativize(source)} imports ${imported.name} across an undeclared layer boundary.")
                    }
                }
            }
            check(expected.isEmpty()) { "Konsist did not analyze ${expected.sorted().joinToString()}." }
        }
}
