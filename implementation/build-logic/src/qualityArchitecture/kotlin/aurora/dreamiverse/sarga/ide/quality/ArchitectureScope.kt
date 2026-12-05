package aurora.dreamiverse.sarga.ide.quality

import java.nio.file.Path
import kotlin.io.path.div
import kotlin.io.path.isDirectory
import kotlin.io.path.readLines

internal data class ModuleOwner(
    val directory: Path,
    val namespace: String,
    val layer: String,
) {
    val sources: Path get() = directory / "src/main/kotlin"

    val bytecode: List<Path> get() =
        listOf(
            directory / "build/classes/kotlin/main",
            directory / "build/classes/java/main",
        ).filter(Path::isDirectory)

    fun owns(name: String): Boolean = name == namespace || name.startsWith("$namespace.")

    fun canDependOn(target: ModuleOwner): Boolean =
        when {
            this == target -> true
            target.layer == "catalogue" || layer == "catalogue" || layer == "contract" -> false
            namespace in compositionRoots -> target.layer in compositionLayers
            else -> target.layer == "contract"
        }

    companion object {
        private val compositionRoots =
            setOf(
                "aurora.dreamiverse.sarga.ide.adapter.languageserver",
                "aurora.dreamiverse.sarga.ide.adapter.debugprotocol",
            )
        private val compositionLayers = setOf("contract", "integration", "service", "client")

        fun from(
            root: Path,
            relativeName: String,
        ): ModuleOwner {
            val relative = Path.of(relativeName)
            require(!relative.isAbsolute && relative.nameCount >= 2 && relative.normalize() == relative) {
                "Invalid module inventory path: $relativeName"
            }
            if (relative.startsWith("sarga-catalogue-generator")) {
                return ModuleOwner(root / relative, "aurora.dreamiverse.sarga.ide.catalogue", "catalogue")
            }
            require(relative.startsWith("sarga-ide-plugin")) { "Unrecognized product module: $relativeName" }
            val layer = relative.getName(1).toString()
            require(layer in setOf("adapter", "client", "contract", "integration", "service")) {
                "Unrecognized IDE module layer: $layer"
            }
            val packageSuffix =
                relative.drop(1).joinToString(".") { segment ->
                    segment.toString().replace("-", if (layer == "adapter") "" else ".")
                }
            return ModuleOwner(root / relative, "aurora.dreamiverse.sarga.ide.$packageSuffix", layer)
        }
    }
}

internal class ArchitectureScope(
    root: Path,
    manifest: Path,
) {
    val modules = manifest.readLines().filter(String::isNotBlank).map { ModuleOwner.from(root, it) }

    init {
        check(modules.isNotEmpty() && modules.map { it.namespace }.distinct().size == modules.size) {
            "The architecture check needs unique module namespaces."
        }
    }

    fun owner(name: String): ModuleOwner? = modules.firstOrNull { it.owns(name) }

    fun denied(
        origin: ModuleOwner,
        destination: String,
    ): Boolean {
        val target = owner(destination)
        if (target != null) return !origin.canDependOn(target)
        return destination.startsWith("aurora.dreamiverse.sarga.")
    }
}
