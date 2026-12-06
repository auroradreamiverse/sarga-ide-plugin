package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.HexFormat

/** Routes saved definition reads and reviewed conversion through the workspace's Creative pipeline client. */
internal class PipelineDefinitionDispatch(
    private val clients: SargaClientComposition,
    private val scopes: PipelineSourceScopes,
) {
    fun inspect(query: PipelineSourceQuery): Result<PipelineSourceInspection> =
        useScope(query.source, query.workspace) { binding ->
            val bytes =
                try {
                    Files.newInputStream(binding.path, NOFOLLOW_LINKS).use { it.readAllBytes() }
                } catch (_: IOException) {
                    return@useScope changedPipelineSource()
                }
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (digest != query.source.contentDigest) return@useScope changedPipelineSource()
            when (val current = scopes.recheck(binding, query.source)) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    try {
                        val text = bytes.decodeToString(throwOnInvalidSequence = true)
                        Result.success(PipelineSourceInspection(query.source, binding.workspace, text))
                    } catch (_: IOException) {
                        workspaceFailure("pipeline.source-format", "Inspect a saved UTF-8 pipeline source definition.")
                    }
                }
            }
        }

    fun validate(query: PipelineSourceQuery): Result<List<Diagnostic>> =
        useScope(query.source, query.workspace) { binding ->
            val result =
                when (val selected = clients.pipelineSourceClient(binding.workspace, binding.sdk)) {
                    is Result.Failure -> selected
                    is Result.Success -> selected.value.validatePipelineSource(query.source)
                }
            when (val current = scopes.recheck(binding, query.source)) {
                is Result.Failure -> current
                is Result.Success -> result
            }
        }

    fun previewConversion(selection: PipelineConversionSelection): Result<PipelineConversionReview> =
        useScope(selection.source, selection.workspace) { binding ->
            val output = localPath(selection.output)
            val prerequisite = pipelineConversionPrerequisite(binding)
            when {
                output == null || output == binding.path -> {
                    workspaceFailure(
                        "pipeline.output",
                        "Choose a local conversion destination distinct from the source.",
                    )
                }

                prerequisite != null -> {
                    Result.failure(listOf(prerequisite))
                }

                else -> {
                    reviewConversion(selection, binding)
                }
            }
        }

    private fun reviewConversion(
        selection: PipelineConversionSelection,
        binding: PipelineSourceBinding,
    ): Result<PipelineConversionReview> =
        when (val available = clients.pipelineSourceActions(binding.workspace, binding.sdk)) {
            is Result.Failure -> {
                available
            }

            is Result.Success -> {
                when {
                    PipelineSourceAction.CONVERT !in available.value -> {
                        workspaceFailure(
                            "pipeline.convert-unavailable",
                            "Select an SDK supporting standalone pipeline conversion.",
                        )
                    }

                    else -> {
                        when (val current = scopes.recheck(binding, selection.source)) {
                            is Result.Failure -> {
                                current
                            }

                            is Result.Success -> {
                                Result.success(
                                    PipelineConversionReview(selection, binding.sdk, selection.approvalFingerprint),
                                )
                            }
                        }
                    }
                }
            }
        }

    fun convert(
        review: PipelineConversionReview,
        grant: ActionGrant,
    ): Result<ArtefactRef> =
        when (val current = previewConversion(review.selection)) {
            is Result.Failure -> {
                current
            }

            is Result.Success -> {
                val selection = review.selection
                if (review != current.value || !selection.isApprovedBy(grant)) {
                    workspaceFailure(
                        "pipeline.unapproved",
                        "Approve conversion for the exact saved definition, format and destination.",
                    )
                } else {
                    when (val selected = clients.pipelineSourceClient(selection.workspace, review.sdk)) {
                        is Result.Failure -> selected
                        is Result.Success -> selected.value.convertPipelineSource(selection, grant)
                    }
                }
            }
        }

    private inline fun <T> useScope(
        source: PipelineSourceSelection,
        workspace: WorkspaceRef,
        read: (PipelineSourceBinding) -> Result<T>,
    ): Result<T> =
        when (val scoped = scopes.resolve(source, workspace)) {
            is Result.Failure -> scoped
            is Result.Success -> read(scoped.value)
        }
}

internal data class PipelineSourceQuery(
    val workspace: WorkspaceRef,
    val source: PipelineSourceSelection,
)

internal data class PipelineSourceInspection(
    val source: PipelineSourceSelection,
    val workspace: WorkspaceRef,
    val text: String,
)

internal data class PipelineConversionReview(
    val selection: PipelineConversionSelection,
    val sdk: String,
    val approvalFingerprint: String,
)
