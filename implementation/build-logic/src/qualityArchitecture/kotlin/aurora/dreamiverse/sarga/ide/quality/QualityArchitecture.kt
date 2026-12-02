package aurora.dreamiverse.sarga.ide.quality

import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText
import kotlin.system.exitProcess

private const val REQUIRED_ARGUMENT_COUNT = 4

/** Runs the source or bytecode boundary check in an isolated analyzer JVM. */
fun main(args: Array<String>) {
    require(args.size == REQUIRED_ARGUMENT_COUNT) {
        "Pass the analyzer, implementation root, module manifest and report path."
    }
    val (analyzer, implementation, modules) = args
    val root = Path.of(implementation).toAbsolutePath().normalize()
    val scope = ArchitectureScope(root, Path.of(modules))
    val problems =
        when (analyzer) {
            "konsist" -> KonsistQuality(scope, root).check()
            "archunit" -> ArchUnitQuality(scope).check()
            else -> error("Expected konsist or archunit.")
        }.distinct().sorted()
    val outcome = "Analyzed ${scope.modules.size} JVM modules. Found ${problems.size} architecture violations."
    val output = Path.of(args.last())
    output.createParentDirectories()
    output.writeText((listOf(outcome) + problems).joinToString("\n", postfix = "\n"))
    println(outcome)
    if (problems.isNotEmpty()) exitProcess(1)
}
