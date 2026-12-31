package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import java.nio.file.Files
import java.nio.file.Path

internal val targetsRequired =
    diagnostic("actions.target", "Select a declared target or prepare the project's Gradle model.")
private val gradleFiles = listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle")

internal fun capability(
    id: String,
    label: String,
    targets: List<TargetModel>,
    operation: String,
): ContextualAction =
    action(id, label, targets.map { candidate(it, diagnostic = capabilityDiagnostic(it, operation)) }, targetsRequired)

internal fun capabilityDiagnostic(
    target: TargetModel,
    operation: String,
): Diagnostic? =
    if (operation in target.capabilities.available) {
        null
    } else {
        target.capabilities.unavailable[operation]
            ?: diagnostic(
                "actions.capability",
                "The selected SDK does not advertise $operation for ${targetLabel(target)}.",
            )
    }

internal fun supportsPublicPipelineRun(target: TargetModel): Boolean =
    target.capabilities.available.containsAll(listOf("run", "run pipeline list"))

internal fun reviewedPipelineRunDiagnostic(target: TargetModel): Diagnostic? =
    capabilityDiagnostic(target, "pipeline.graph") ?: capabilityDiagnostic(target, "pipeline.start")

internal fun action(
    id: String,
    label: String,
    choices: List<ContextualActionCandidate>,
    empty: Diagnostic? = null,
): ContextualAction {
    val distinct = choices.distinct()
    val problem =
        if (distinct.isEmpty()) {
            empty
        } else {
            distinct
                .firstOrNull()
                ?.diagnostic
                ?.takeIf { distinct.all { choice -> choice.diagnostic != null } }
        }
    return ContextualAction(id, label, distinct, problem)
}

internal fun candidate(
    model: TargetModel,
    diagnostic: Diagnostic? = null,
    requiresPreparation: Boolean = false,
): ContextualActionCandidate =
    ContextualActionCandidate(
        label = targetLabel(model),
        target = model.ref,
        requiresGradlePreparation = requiresPreparation,
        preparationFingerprint = if (requiresPreparation) ProjectClientApi.preparationFingerprint(model.ref) else null,
        diagnostic = diagnostic,
    )

internal fun targetLabel(model: TargetModel): String = "${model.ref.module.trimEnd(':')}:${model.ref.target}"

internal fun gradleProject(project: ProjectSnapshot): Boolean {
    val root = Path.of(project.workspace.root)
    return gradleFiles.any { Files.isRegularFile(root.resolve(it)) }
}

internal fun noSelection(selection: String): Diagnostic =
    diagnostic("actions.prerequisite", "Configure or select $selection for this action.")

private fun diagnostic(
    code: String,
    message: String,
): Diagnostic = Diagnostic(code, "error", message, null, null, null)
