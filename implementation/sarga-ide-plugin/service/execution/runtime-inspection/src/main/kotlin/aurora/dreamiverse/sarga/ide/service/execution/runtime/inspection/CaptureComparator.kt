package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture

internal class CaptureComparator {
    private val images = CaptureImages()

    fun compare(before: RuntimeCapture, after: RuntimeCapture): Result<ComparisonView> {
        if (!validCapture(before) || !validCapture(after)) {
            return inspectionFailure("inspection.capture-evidence", "Choose captures with attributable build and output evidence.")
        }
        if (before.kind != after.kind) {
            return inspectionFailure("inspection.capture-kind", "Choose captures of the same kind for comparison.")
        }
        val differences = linkedMapOf<String, String>()
        fun compareField(name: String, left: Any?, right: Any?) {
            if (left != right) differences[name] = "${left ?: "unreported"} → ${right ?: "unreported"}"
        }
        val left = before.run
        val right = after.run
        val leftTarget = checkNotNull(left.build.target)
        val rightTarget = checkNotNull(right.build.target)
        compareField("project", leftTarget.workspace.root, rightTarget.workspace.root)
        compareField("module", leftTarget.module, rightTarget.module)
        compareField("target", leftTarget.target, rightTarget.target)
        compareField("build", left.build.identity, right.build.identity)
        compareField("role", left.observedRole, right.observedRole)
        compareField("destination", left.observedDestination, right.observedDestination)
        compareField("world", before.world, after.world)
        compareField("entity", before.entity, after.entity)
        compareField("scene", before.scene, after.scene)
        compareField("frame", before.frame, after.frame)
        compareField("observation", before.observationSequence, after.observationSequence)
        compareField("profile", before.profile, after.profile)
        compareField("format", before.artefact.format, after.artefact.format)
        compareField("content", before.artefact.identity, after.artefact.identity)
        (before.settings.keys + after.settings.keys).sorted().forEach { key ->
            compareField("settings.$key", before.settings[key], after.settings[key])
        }

        val diagnostics = mutableListOf<Diagnostic>()
        val comparable = differences.keys.none { it in comparisonConditions || it.startsWith("settings.") }
        if (!comparable) {
            diagnostics += inspectionDiagnostic(
                "inspection.conditions-differ", "The captures report different runtime or rendering conditions.", "warning",
            )
        }
        if (images.canCompare(before, after)) {
            when (val pixels = images.compare(before.artefact, after.artefact)) {
                is Result.Success -> differences.putAll(pixels.value)
                is Result.Failure -> diagnostics += pixels.diagnostics
            }
        }
        return Result.success(ComparisonView(before.artefact, after.artefact, differences, diagnostics))
    }
}

private val comparisonConditions =
    setOf("project", "module", "target", "role", "destination", "world", "entity", "scene", "frame", "profile")

private val RunRef.observedRole: String get() = nativeBinding?.roleId ?: role
private val RunRef.observedDestination: String get() = nativeBinding?.destinationId ?: destinationId

internal fun validRun(run: RunRef): Boolean =
    run.id.isNotBlank() && run.role.isNotBlank() && run.processId.isNotBlank() && run.destinationId.isNotBlank() &&
        run.build.target != null && run.build.identity.isNotBlank() && run.build.uri.isAbsolute

internal fun validCapture(capture: RuntimeCapture): Boolean =
    validRun(capture.run) && capture.kind.isNotBlank() && capture.profile.isNotBlank() &&
        capture.frame?.let { it >= 0 } != false && capture.observationSequence?.let { it >= 0 } != false &&
        capture.artefact.target == capture.run.build.target &&
        !capture.artefact.producer.isNullOrBlank() && capture.artefact.uri.isAbsolute &&
        capture.artefact.identity.isNotBlank() && capture.artefact.format.isNotBlank()

internal fun inspectionDiagnostic(code: String, message: String, severity: String = "error"): Diagnostic =
    Diagnostic(code, severity, message, null, null, null)

internal fun inspectionFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(inspectionDiagnostic(code, message)))
