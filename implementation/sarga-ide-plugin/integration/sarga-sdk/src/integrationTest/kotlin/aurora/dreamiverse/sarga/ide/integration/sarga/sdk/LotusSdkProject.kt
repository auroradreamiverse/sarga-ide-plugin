package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import java.nio.file.Files
import java.nio.file.Path

internal fun copyLotusProject(
    root: Path,
    name: String,
): Path {
    val repository = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT")))
    val original = repository.resolve("lotus-ring")
    val project = Files.createDirectory(root.resolve(name)).toRealPath()
    val files = listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
    files.forEach { file -> Files.copy(original.resolve(file), project.resolve(file)) }
    Files.walk(original.resolve("src")).use { paths ->
        paths.forEach { path -> Files.copy(path, project.resolve(original.relativize(path))) }
    }
    return project
}
