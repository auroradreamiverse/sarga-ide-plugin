package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSetting
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettings
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettingsPage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettingsRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel

private const val DECLARATION = "Project declaration"
private const val BUILD = "Sarga build inventory"
private const val DECLARED_GAME = "Sarga game target"

internal fun projectSettings(
    project: ProjectSnapshot,
    inventory: Result<BuildHierarchy>,
): ProjectSettings {
    val items = (inventory as? Result.Success)?.value?.items.orEmpty()
    val diagnostic = (inventory as? Result.Failure)?.diagnostics?.firstOrNull()?.message
    val current = project.active
    val overview =
        ProjectSettingsRecord(
            project.workspace.id,
            project.workspace.id,
            listOf(
                field("Source syntax", if (project.dialect.id == "java") "Java" else "Kotlin", DECLARATION),
                field("Active SDK", current?.sdk, BUILD),
                field("Gradle application target", null, "Sarga does not report a configured application target"),
            ),
        )
    val modules =
        project.declaredModules.toSortedMap().map { (id, directory) ->
            ProjectSettingsRecord(id, id, listOf(field("Module directory", directory.toString(), DECLARATION)))
        }
    return ProjectSettings(
        project.workspace,
        listOf(
            ProjectSettingsPage("Project", listOf(overview)),
            ProjectSettingsPage("Gradle Build", modules, "The SDK does not expose editable Gradle build defaults."),
            ProjectSettingsPage("Tools", emptyList()),
            ProjectSettingsPage("Targets", project.targets.map(::targetRecord)),
            ProjectSettingsPage(
                "Executions",
                items
                    .filter {
                        it.kind == BuildHierarchyKind.OPERATION
                    }.map(::buildRecord),
                diagnostic,
            ),
            ProjectSettingsPage(
                "Pipelines",
                items
                    .filter {
                        it.kind == BuildHierarchyKind.PIPELINE
                    }.map(::buildRecord),
                diagnostic,
            ),
        ),
    )
}

private fun targetRecord(target: TargetModel): ProjectSettingsRecord {
    val native = target.gameTarget
    val label = "${target.ref.module} · ${target.ref.target}"
    val fields =
        listOf(
            field("Target kind", target.kind, BUILD),
            field("SDK", target.ref.sdk, BUILD),
            ProjectSetting("Source roots", target.sources.map(Any::toString), BUILD),
            ProjectSetting("Output roots", target.outputs.map(Any::toString), BUILD),
            ProjectSetting("Dependencies", target.dependencies.map { it.coordinate }, BUILD),
            ProjectSetting("Tool profiles", target.profileIds, BUILD),
        )
    val game =
        native
            ?.let {
                listOf(
                    field("Engine baseline", it.engineBaseline, DECLARED_GAME),
                    field("Platform", it.target.platform, DECLARED_GAME),
                    field("Architecture", it.target.abi, DECLARED_GAME),
                    field("Launch role", it.target.role, DECLARED_GAME),
                    field("Toolchain profile", it.target.toolProfileId, DECLARED_GAME),
                    ProjectSetting(
                        "Available variants",
                        target.buildActions
                            .map { action ->
                                action.variant
                            }.distinct(),
                        BUILD,
                    ),
                    field("Configured destination", null, "Sarga does not report a configured destination"),
                )
            }.orEmpty()
    return ProjectSettingsRecord(label, label, fields + game)
}

private fun buildRecord(item: BuildHierarchyItem): ProjectSettingsRecord =
    ProjectSettingsRecord(
        item.id,
        item.selector,
        listOf(
            field("Source", item.source?.toString(), DECLARATION),
            field("Operation type", item.sourceType, DECLARATION),
            field("Target", item.targetId, DECLARATION),
            ProjectSetting("Inputs", item.inputProducers, DECLARATION),
            ProjectSetting("Measurement sets", item.measurementInputs, DECLARATION),
            ProjectSetting("Outputs", item.outputs, DECLARATION),
            ProjectSetting("Steps", item.stages.map { it.selector }, DECLARATION),
        ),
    )

private fun field(
    label: String,
    value: String?,
    source: String,
) = ProjectSetting(label, listOfNotNull(value), source)
