package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Discovers the selected SDK's operations and projects their availability into the editor's target model. */
internal class SdkTargetCapabilities(
    private val channel: SdkConnection,
) {
    fun describe(target: TargetRef): Result<CapabilitySet> {
        if (target.workspace != channel.workspace) {
            return sdkFailure("sdk.workspace", "The SDK binding is for another project revision.")
        }
        val available = (channel.commands - "docs" + channel.installedModules).toMutableSet()
        val gaps =
            setOf(
                "semantic tokens",
                "refactoring",
                "visual inspection",
                "typed pipeline graph",
                "typed asset catalogue",
                "native asset conversion",
                "typed storyboard catalogue",
                "board-scoped storyboard production",
                "device testing",
            ).plus(authoring.values).plus(execution.values).associateWith(::unavailable).toMutableMap()
        if (target.dialect == SourceDialect.JAVA) {
            gaps["java authoring"] =
                sdkDiagnostic("sdk.unsupported", "The installed Sarga SDK has no public Java authoring command.")
        }
        if ("ide" in channel.commands) {
            val scope = resolve(target)
            merge(scope, authoring, requireTarget = false, available, gaps)
            merge(scope, execution, requireTarget = true, available, gaps)
        }
        return Result.success(CapabilitySet(available, gaps, channel.revision))
    }

    @Suppress("TooGenericExceptionCaught")
    private fun resolve(target: TargetRef): Result<SdkBuildScope> =
        try {
            Result.success(SdkBuildScope.resolve(target))
        } catch (failure: Exception) {
            sdkFailure(
                "sdk.capability-target",
                failure,
                "Resolve the current Sarga target before checking capabilities.",
            )
        }

    private fun merge(
        scope: Result<SdkBuildScope>,
        features: Map<String, String>,
        requireTarget: Boolean,
        available: MutableSet<String>,
        gaps: MutableMap<String, Diagnostic>,
    ) {
        val result =
            when (scope) {
                is Result.Failure -> {
                    scope
                }

                is Result.Success -> {
                    val (root, target) = scope.value
                    channel.ideAt(root).capabilities(target, features.keys, requireTarget)
                }
            }
        when (result) {
            is Result.Failure -> {
                features.values.forEach { gaps[it] = result.diagnostics.first() }
            }

            is Result.Success -> {
                for ((operation, feature) in features) {
                    if (operation in result.value.available && operation != NATIVE_EDITOR_OPEN) {
                        available.add(operation)
                        available.add(feature)
                        gaps.remove(feature)
                    } else {
                        gaps[feature] = result.value.unavailable[operation] ?: unavailable(feature)
                    }
                }
            }
        }
    }

    private fun unavailable(feature: String): Diagnostic =
        sdkDiagnostic("sdk.unsupported", "The IDE cannot use $feature with the selected Sarga SDK.")

    private companion object {
        const val NATIVE_EDITOR_OPEN = "assets.editor.open"
        val authoring =
            mapOf(
                "editor.analyze" to "source analysis",
                "editor.complete" to "contextual completion",
                "editor.navigate" to "source navigation",
                "editor.describe" to "source descriptions",
                "editor.edits.preview" to "editor edit previews",
            )
        val execution =
            mapOf(
                "build.actions.list" to "native build actions",
                "build.start" to "native build execution",
                "run.destinations.list" to "run destinations",
                "run.plan" to "run preview",
                "run.launch" to "reviewed launch",
                "run.control" to "run control",
                "debug.attach" to "runtime debug",
                "runtime.inspect" to "runtime inspection",
                "runtime.capture" to "runtime capture",
                "receipts.list" to "saved artefact inventory",
                "receipts.open" to "saved artefact inspection",
                "assets.search" to "typed asset catalogue",
                "assets.inspect" to "native asset inspection",
                "assets.recipes.list" to "asset recipes",
                "assets.apply" to "native asset conversion",
                "storyboards.query" to "typed storyboard catalogue",
                "storyboards.actions.list" to "storyboard production actions",
                "storyboards.produce" to "board-scoped storyboard production",
                "media.query" to "typed media preview",
                "media.render" to "range rendering",
                "media.frames.open" to "saved frame lookup",
                "media.handoff.plan" to "native media review",
                "media.handoff.open" to "native media open",
                "tests.discover" to "typed test discovery",
                "tests.start" to "native test cases and destination matrix execution",
                "tests.retry" to "native test cell retry",
                "evidence.compare" to "structured test or performance evidence comparison",
                "delivery.channels.list" to "delivery channels",
                "delivery.plan" to "delivery planning",
                "delivery.submit" to "reviewed delivery submission",
                "delivery.status" to "delivery status",
                NATIVE_EDITOR_OPEN to "native asset handoff",
            )
    }
}
