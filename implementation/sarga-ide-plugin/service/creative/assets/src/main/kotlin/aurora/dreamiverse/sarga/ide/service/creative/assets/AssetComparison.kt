package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class AssetComparison {
    fun compare(
        before: AssetView,
        after: AssetView,
    ): Result<ComparisonView> {
        val left = before.asset
        val right = after.asset
        val leftTarget = left.target
        val rightTarget = right.target
        if (leftTarget == null || rightTarget == null || !inScope(before, leftTarget) || !inScope(after, rightTarget)) {
            return assetFailure("asset.comparison-selection", "Choose assets with attributable revision evidence.")
        }
        val changes = linkedMapOf<String, String>()

        fun compareField(
            name: String,
            previous: Any?,
            current: Any?,
        ) {
            if (previous != current) changes[name] = "${previous ?: "unreported"} → ${current ?: "unreported"}"
        }
        compareField("project", leftTarget.workspace.root, rightTarget.workspace.root)
        compareField("module", leftTarget.module, rightTarget.module)
        compareField("target", leftTarget.target, rightTarget.target)
        compareField("path", left.uri, right.uri)
        compareField("format", left.format, right.format)
        compareField("content", left.identity, right.identity)
        compareField("producer", left.producer, right.producer)
        compareField("source", left.source, right.source)
        (before.metadata.keys + after.metadata.keys).sorted().forEach { key ->
            compareField("asset.$key", before.metadata[key], after.metadata[key])
        }
        (before.settings.keys + after.settings.keys).sorted().forEach { key ->
            compareField("settings.$key", before.settings[key], after.settings[key])
        }
        compareField("dependencies", before.dependencies.toSet(), after.dependencies.toSet())
        compareField("usages", before.usedBy.toSet(), after.usedBy.toSet())
        compareField("variants", before.variants.toSet(), after.variants.toSet())
        compareField("asset.sources", before.provenance?.sources?.toSet(), after.provenance?.sources?.toSet())
        compareField(
            "asset.graphUsages",
            before.provenance?.graphUsages?.toSet(),
            after.provenance?.graphUsages?.toSet(),
        )
        compareField(
            "asset.inputReceipts",
            before.provenance?.dependencies?.toSet(),
            after.provenance?.dependencies?.toSet(),
        )
        compareField(
            "asset.derivedReceipts",
            before.provenance?.derivedVariants?.toSet(),
            after.provenance?.derivedVariants?.toSet(),
        )
        compareField("previews", before.previews.toSet(), after.previews.toSet())
        compareField("validation", before.diagnostics.toSet(), after.diagnostics.toSet())
        val scope =
            assetDiagnostic("asset.metadata-comparison", "Comparison uses recorded metadata and receipts.", "info")
        return Result.success(ComparisonView(left, right, changes, listOf(scope)))
    }
}

internal fun assetDiagnostic(
    code: String,
    message: String,
    severity: String = "error",
) = Diagnostic(code, severity, message, null, null, null)

internal fun assetFailure(
    code: String,
    message: String,
) = Result.Failure(listOf(assetDiagnostic(code, message)))
