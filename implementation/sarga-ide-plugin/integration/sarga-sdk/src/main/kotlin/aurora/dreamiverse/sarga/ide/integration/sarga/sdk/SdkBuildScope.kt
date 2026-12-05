package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Pins the published Sarga project that owns the imported build target. */
internal data class SdkBuildScope(
    val root: Path,
    val target: TargetRef,
) {
    fun declaresTarget(): Boolean = declares(declarationsFile(root), target.sdkTargetId())

    companion object {
        fun declarationsFile(root: Path): Path = root.resolve(DECLARATIONS)

        fun resolve(target: TargetRef): SdkBuildScope {
            val root = Path.of(target.workspace.root).toRealPath()
            val directory = target.moduleRoot?.let { Path.of(it).toRealPath() }
            if (directory == null || directory == root) return SdkBuildScope(root, target)
            require(directory.startsWith(root)) { "The Sarga module directory must be inside the open workspace." }
            val localTarget = target.target.substringAfterLast(':')
            val local =
                !declares(declarationsFile(root), target.sdkTargetId()) &&
                    declares(declarationsFile(directory), ":$localTarget")
            return if (local) {
                SdkBuildScope(directory, target.copy(module = ":", target = localTarget))
            } else {
                SdkBuildScope(root, target)
            }
        }

        private fun declares(
            declarations: Path,
            targetId: String,
        ): Boolean {
            if (!Files.isRegularFile(declarations, NOFOLLOW_LINKS)) return false
            return Files.newInputStream(declarations, NOFOLLOW_LINKS).use { input ->
                sdkIdeJson.readTree(input).items("targets").any { sdkIdeText(it, "id") == targetId }
            }
        }

        private const val DECLARATIONS = "sarga.project.json"
    }
}
