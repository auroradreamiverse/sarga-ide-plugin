package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.nio.file.Files
import java.nio.file.Path

internal const val LOTUS_UNSUPPORTED_UNREAL = "Unsupported official library capability requirement: sarga.unreal"

internal fun Result<*>.rejectsLotusOfficialCapability(): Boolean =
    this is Result.Failure && diagnostics.any { it.message.removeSuffix(".") == LOTUS_UNSUPPORTED_UNREAL }

internal fun copyLotusProject(
    root: Path,
    name: String,
): Path {
    val repository = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT")))
    val candidates = listOf(repository, repository.resolve("kotlin"), repository.resolve("lotus-ring"))
    val original =
        requireNotNull(candidates.firstOrNull { Files.isRegularFile(it.resolve("sarga.project.json")) }) {
            "No published LotusRing project found at $repository."
        }
    val project = Files.createDirectory(root.resolve(name)).toRealPath()
    val files = listOf("sarga.build.json", "sarga.run.json", "sarga.project.json", "blender-package.local.properties")
    files.forEach { file -> Files.copy(original.resolve(file), project.resolve(file)) }
    Files.walk(original.resolve("src")).use { paths ->
        paths.forEach { path -> Files.copy(path, project.resolve(original.relativize(path))) }
    }
    return project
}
