package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Resolves the same saved definition and SDK binding for menu discovery and dispatch. */
internal class PipelineSourceScopes(
    private val workspaces: SargaWorkspaceService,
) {
    fun resolve(
        source: PipelineSourceSelection,
        expected: WorkspaceRef?,
    ): Result<PipelineSourceBinding> {
        val path = localPath(source.uri)
        val scoped = path?.let { binding(source, it) }
        return when {
            scoped == null -> {
                workspaceFailure(
                    "actions.pipeline-source",
                    "Select an exact saved local pipeline definition.",
                )
            }

            expected != null && expected != scoped.workspace -> {
                stalePipelineWorkspace()
            }

            !matchesPipelineSource(
                path,
                Path.of(scoped.workspace.root),
                source.contentDigest,
            ) -> {
                changedPipelineSource()
            }

            else -> {
                Result.success(scoped)
            }
        }
    }

    fun recheck(
        previous: PipelineSourceBinding,
        source: PipelineSourceSelection,
    ): Result<Unit> =
        when (val current = resolve(source, previous.workspace)) {
            is Result.Failure -> {
                current
            }

            is Result.Success -> {
                if (current.value != previous || previous.project?.let(workspaces::current) is Result.Failure) {
                    stalePipelineWorkspace()
                } else {
                    Result.success(Unit)
                }
            }
        }

    private fun binding(
        source: PipelineSourceSelection,
        path: Path,
    ): PipelineSourceBinding? {
        val project = workspaces.projectFor(source.uri)
        val workspace =
            project?.workspace ?: path.parent?.toUri()?.let { WorkspaceRef("pipeline-source:$it", it, 0) }
                ?: return null
        val sdk = (project?.active ?: project?.targets?.firstOrNull()?.ref)?.sdk ?: "sarga"
        return PipelineSourceBinding(workspace, project?.workspace, path, sdk)
    }
}

internal data class PipelineSourceBinding(
    val workspace: WorkspaceRef,
    val project: WorkspaceRef?,
    val path: Path,
    val sdk: String,
)

internal fun matchesPipelineSource(
    path: Path?,
    root: Path,
    identity: String,
): Boolean =
    try {
        val local = path?.takeIf { it.startsWith(root) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
        if (local != null && local.toRealPath() == local) {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(local, NOFOLLOW_LINKS).use { input ->
                DigestInputStream(input, digest).transferTo(OutputStream.nullOutputStream())
            }
            HexFormat.of().formatHex(digest.digest()) == identity
        } else {
            false
        }
    } catch (_: IOException) {
        false
    }

internal fun pipelineConversionPrerequisite(binding: PipelineSourceBinding): Diagnostic? =
    if (Files.isRegularFile(Path.of(binding.workspace.root).resolve("sarga.build.json"), NOFOLLOW_LINKS)) {
        null
    } else {
        Diagnostic(
            "pipeline.project-required",
            "error",
            "Open the saved definition in a Sarga project with a sarga.build.json identity to convert it.",
            null,
            null,
            null,
        )
    }

internal fun changedPipelineSource() =
    workspaceFailure("pipeline.source-changed", "Choose the current saved pipeline definition.")

internal fun stalePipelineWorkspace() =
    workspaceFailure("actions.workspace-stale", "Select the current workspace revision for this definition.")
