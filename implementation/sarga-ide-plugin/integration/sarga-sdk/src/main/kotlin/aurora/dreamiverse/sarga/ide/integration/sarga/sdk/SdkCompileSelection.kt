package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.nio.file.Path

/** Validates the exact runnable selector accepted by the public SDK compile command. */
internal class SdkCompileSelection(
    private val channel: SdkConnection,
    private val reports: SdkResultMapper,
    private val root: Path,
) {
    fun check(
        target: TargetRef,
        selector: String,
    ): Result<List<Diagnostic>> {
        val canSearchOperations = "run search" in channel.commands
        val canSearchPipelines = "run pipeline search" in channel.commands
        if (!canSearchOperations && !canSearchPipelines) {
            return channel.unsupported("validation of the requested compile selection")
        }
        val project = root.toRealPath()
        val catalogue = SdkPipelineCatalogue(channel, reports, project)
        val revision = catalogue.revision(project)
        val operation =
            if (canSearchOperations) findOperation(target, selector) else Result.success(false)
        val result =
            when (operation) {
                is Result.Failure -> {
                    operation
                }

                is Result.Success -> {
                    if (operation.value) Result.success(emptyList()) else checkPipeline(target, selector, catalogue)
                }
            }
        return if (revision != catalogue.revision(project)) {
            sdkFailure(
                "sdk.compile-selection",
                "The CLI project declarations changed during compile validation.",
            )
        } else {
            result
        }
    }

    private fun checkPipeline(
        target: TargetRef,
        selector: String,
        catalogue: SdkPipelineCatalogue,
    ): Result<List<Diagnostic>> {
        val pipeline =
            if ("run pipeline search" in channel.commands) {
                catalogue.find(target, selector)
            } else {
                Result.success(null)
            }
        return when (pipeline) {
            is Result.Failure -> {
                pipeline
            }

            is Result.Success -> {
                if (pipeline.value?.runnable == true) {
                    Result.success(emptyList())
                } else {
                    sdkFailure(
                        "sdk.compile-selection",
                        "Select a runnable operation or pipeline for SDK compilation of $selector. " +
                            "For a model target, choose its declared Gradle compile task.",
                    )
                }
            }
        }
    }

    private fun findOperation(
        target: TargetRef,
        selector: String,
    ): Result<Boolean> {
        var page = 1
        var pageCount: Int
        var totalCount: Long? = null
        var found: Boolean
        do {
            val arguments =
                listOf(
                    "-C",
                    root.toString(),
                    "run",
                    "search",
                    selector,
                    "--format",
                    "json",
                    "--page-size",
                    SdkCataloguePage.PAGE_SIZE.toString(),
                    "--page",
                    page.toString(),
                )
            val reply = channel.execute(arguments)
            if (reply.exitCode != 0) return reports.failure(reply, target)
            val response =
                SdkCataloguePage.read(reply.output, page, "The CLI returned an invalid operation catalogue page.")
            require(totalCount == null || response.totalCount == totalCount) {
                "The CLI operation catalogue changed during compile validation."
            }
            totalCount = response.totalCount
            found = response.rows.any { it.path("id").textValue() == selector }
            pageCount = response.pageCount
            page++
        } while (!found && page <= pageCount)
        return Result.success(found)
    }
}
