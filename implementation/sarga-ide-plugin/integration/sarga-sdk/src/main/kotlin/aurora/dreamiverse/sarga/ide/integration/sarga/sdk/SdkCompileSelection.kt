package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Path

/** Validates the exact runnable selector accepted by the public SDK compile command. */
internal class SdkCompileSelection(
    private val channel: SdkConnection,
    private val reports: SdkResultMapper,
    private val root: Path,
) {
    private val json = ObjectMapper()

    fun check(
        target: TargetRef,
        selector: String,
    ): Result<List<Diagnostic>> {
        val canSearchOperations = "run search" in channel.commands
        val canSearchPipelines = "run pipeline search" in channel.commands
        if (!canSearchOperations && !canSearchPipelines) {
            return channel.unsupported("validation of the requested compile selection")
        }
        val operation =
            if (canSearchOperations) findOperation(target, selector) else Result.success(false)
        return when (operation) {
            is Result.Failure -> {
                operation
            }

            is Result.Success -> {
                if (operation.value) Result.success(emptyList()) else checkPipeline(target, selector)
            }
        }
    }

    private fun checkPipeline(
        target: TargetRef,
        selector: String,
    ): Result<List<Diagnostic>> {
        val pipeline =
            if ("run pipeline search" in channel.commands) {
                SdkPipelineCatalogue(channel, reports, root.toRealPath()).find(target, selector)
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
        var found: Boolean
        do {
            val arguments =
                listOf("-C", root.toString(), "run", "search", selector, "--format", "json", "--page", page.toString())
            val reply = channel.execute(arguments)
            if (reply.exitCode != 0) return reports.failure(reply, target)
            val response = json.readTree(reply.output)
            val rows = response.path("rows")
            val count = response.path("pageCount")
            require(
                response.path("page").intValue() == page && rows.isArray && count.isIntegralNumber &&
                    count.intValue() >= 0,
            ) {
                "The CLI returned an invalid operation catalogue page."
            }
            found = rows.any { it.path("id").textValue() == selector }
            pageCount = count.intValue()
            page++
        } while (!found && page <= pageCount)
        return Result.success(found)
    }
}
