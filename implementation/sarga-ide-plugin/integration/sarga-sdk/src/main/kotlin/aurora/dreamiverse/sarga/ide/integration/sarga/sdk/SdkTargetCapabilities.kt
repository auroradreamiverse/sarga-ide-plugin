package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Discovers the selected SDK's operations and projects their availability into the editor's target model. */
internal class SdkTargetCapabilities(
    private val channel: SdkConnection,
) {
    fun describe(target: TargetRef): Result<CapabilitySet> {
        if (target.workspace != channel.workspace) {
            return sdkFailure("sdk.workspace", "The SDK binding is for another project revision.")
        }
        return Result.success(if ("ide" in channel.commands) readTarget(target) else capabilityView(null))
    }

    private fun readTarget(target: TargetRef): CapabilitySet {
        val scope = resolve(target)
        val editor = read(scope, legacyAuthoring.keys, requireTarget = false)
        val native = readNative(scope)
        return capabilityView(
            (native as? Result.Success)?.value?.gameTarget,
            legacyAuthoring to editor,
            (execution + addedOperations) to native,
        )
    }

    fun fromPublished(scoped: CapabilitySet): CapabilitySet =
        capabilityView(scoped.gameTarget, (legacyAuthoring + execution + addedOperations) to Result.success(scoped))

    private fun capabilityView(
        gameTarget: PublishedGameTarget?,
        vararg reads: Pair<Map<String, String>, Result<CapabilitySet>>,
    ): CapabilitySet {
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
            ).plus(legacyAuthoring.values)
                .plus(execution.values)
                .plus(addedOperations.values)
                .associateWith(::unavailable)
                .toMutableMap()
        for ((features, result) in reads) {
            merge(result, features, available, gaps)
        }
        return CapabilitySet(available, gaps, channel.revision, gameTarget)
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

    private fun read(
        scope: Result<SdkBuildScope>,
        operations: Set<String>,
        requireTarget: Boolean,
    ): Result<CapabilitySet> =
        when (scope) {
            is Result.Failure -> {
                scope
            }

            is Result.Success -> {
                val (root, target) = scope.value
                channel.ideAt(root).capabilities(target, operations, requireTarget)
            }
        }

    private fun readNative(scope: Result<SdkBuildScope>): Result<CapabilitySet> =
        when (val all = read(scope, emptySet(), requireTarget = true)) {
            is Result.Success -> {
                all
            }

            is Result.Failure -> {
                val code = all.diagnostics.singleOrNull()?.code
                if (code in setOf("PROVIDER_EXCEPTION", "INVALID_REQUEST")) {
                    read(scope, execution.keys, requireTarget = true)
                } else {
                    all
                }
            }
        }

    private fun merge(
        result: Result<CapabilitySet>,
        features: Map<String, String>,
        available: MutableSet<String>,
        gaps: MutableMap<String, Diagnostic>,
    ) {
        when (result) {
            is Result.Failure -> {
                features.values.forEach { gaps[it] = result.diagnostics.first() }
            }

            is Result.Success -> {
                available.addAll(result.value.available)
                gaps.putAll(result.value.unavailable)
                for ((operation, feature) in features) {
                    if (operation in result.value.available) {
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
        val legacyAuthoring =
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
                "tests.discover" to "typed test discovery",
                "tests.start" to "native test cases and destination matrix execution",
                "tests.retry" to "native test cell retry",
                "evidence.compare" to "structured test or performance evidence comparison",
                "delivery.channels.list" to "delivery channels",
                "delivery.plan" to "delivery planning",
                "delivery.submit" to "reviewed delivery submission",
                "delivery.status" to "delivery status",
                "assets.editor.open" to "native asset handoff",
            )

        val addedOperations =
            mapOf(
                "editor.exports.list" to "target-visible exports",
                "project.starters.list" to "SDK project starters",
                "pipeline.graph" to "typed pipeline graph",
                "pipeline.start" to "reviewed pipeline execution",
                "run.install" to "device installation",
                "debug.launch" to "configuration-stop debugger launch",
                "receipts.publish" to "external artefact publication",
                "storyboards.timeline.resolve" to "resolved storyboard timing",
                "media.render.options" to "media render options",
                "media.frames.open" to "saved media frames",
                "media.handoff.plan" to "reviewed native media handoff",
                "media.handoff.open" to "native media opening",
                "tests.matrices.open" to "retained test matrices",
            )
    }
}
