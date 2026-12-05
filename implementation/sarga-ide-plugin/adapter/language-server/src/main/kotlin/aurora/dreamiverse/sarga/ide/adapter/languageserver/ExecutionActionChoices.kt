package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExecutionClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel

/** Builds contextual selections from the exact SDK build and launch catalogues. */
internal class ExecutionActionChoices(
    private val workspaces: SargaWorkspaceService,
    private val execution: ExecutionClientApi,
) {
    fun actions(
        targets: List<TargetModel>,
        project: ProjectSnapshot?,
    ): List<ContextualAction> =
        buildList {
            val choices = targets.flatMap { builds(it, project) }
            add(action("build.target", "Build Target", choices, targetsRequired))
            val nativeActions = choices.filter { it.buildAction != null }
            add(
                action(
                    "build.choose-action",
                    "Choose Build Action",
                    nativeActions,
                    noSelection("a native build action"),
                ),
            )

            val games = targets.filter { it.gameTarget != null }
            if (games.isNotEmpty()) {
                val native = choices.filter { choice -> games.any { it.ref == choice.target } }
                add(action("game.build", "Build Game", native))
                val packages =
                    native.filter { choice ->
                        choice.buildAction?.stages?.any(packageStages::contains) ==
                            true
                    }
                add(action("game.package", "Package Game", packages, noSelection("a package build action")))
                val launchable = games.filter { it.gameTarget?.target?.role != "content" }
                if (launchable.isNotEmpty()) {
                    add(action("game.destination", "Choose Destination", launchable.flatMap(::destinations)))
                    add(action("game.run", "Run Game", nativeEntries(launchable, native, "run.plan")))
                    add(action("game.debug", "Debug Game", nativeEntries(launchable, native, "debug.launch")))
                }
                add(capability("game.results", "View Game Results", games, "receipts.list"))
                add(capability("run.saved-build", "Run Saved Build", games, "receipts.list"))
            }
        }

    fun builds(
        target: TargetModel,
        project: ProjectSnapshot?,
    ): List<ContextualActionCandidate> =
        when {
            workspaces.requireTarget(target.ref) is Result.Failure && project?.let(::gradleProject) == true -> {
                listOf(candidate(target, requiresPreparation = true))
            }

            "build.actions.list" in target.capabilities.available -> {
                when (val catalogue = execution.buildCatalogue.actions(target.ref)) {
                    is Result.Failure -> {
                        listOf(candidate(target, diagnostic = catalogue.diagnostics.firstOrNull()))
                    }

                    is Result.Success -> {
                        catalogue.value.map { buildCandidate(target, it) }.ifEmpty {
                            listOf(candidate(target, diagnostic = noSelection("an eligible build action")))
                        }
                    }
                }
            }

            "gradle" in target.capabilities.available -> {
                listOf(candidate(target))
            }

            project?.let(::gradleProject) == true -> {
                listOf(candidate(target, requiresPreparation = true))
            }

            else -> {
                listOf(candidate(target, diagnostic = capabilityDiagnostic(target, "build.actions.list")))
            }
        }

    private fun buildCandidate(
        target: TargetModel,
        build: BuildAction,
    ): ContextualActionCandidate =
        candidate(target, diagnostic = build.prerequisites.firstOrNull()).copy(
            label = "${targetLabel(target)} · ${build.id} · ${build.variant}",
            buildAction = build,
            role = build.native?.role ?: build.roles.singleOrNull(),
        )

    private fun destinations(target: TargetModel): List<ContextualActionCandidate> {
        val prerequisite = capabilityDiagnostic(target, "run.destinations.list")
        return if (prerequisite != null) {
            listOf(candidate(target, diagnostic = prerequisite))
        } else {
            when (val choices = execution.destinations(target.ref)) {
                is Result.Failure -> {
                    listOf(candidate(target, diagnostic = choices.diagnostics.firstOrNull()))
                }

                is Result.Success -> {
                    choices.value
                        .map { destination ->
                            candidate(target, diagnostic = destination.prerequisites.firstOrNull()).copy(
                                label = destination.id,
                                destination = destination,
                            )
                        }.ifEmpty {
                            listOf(
                                candidate(target, diagnostic = noSelection("a compatible launch destination")),
                            )
                        }
                }
            }
        }
    }

    private fun nativeEntries(
        targets: List<TargetModel>,
        builds: List<ContextualActionCandidate>,
        operation: String,
    ): List<ContextualActionCandidate> =
        targets
            .flatMap { target ->
                val gap = capabilityDiagnostic(target, operation)
                val entries =
                    builds.filter { it.target == target.ref }.flatMap { choice ->
                        val build = choice.buildAction?.native
                        build?.entryIds.orEmpty().map { entry ->
                            choice.copy(
                                label = "${targetLabel(target)} · $entry",
                                entryId = entry,
                                diagnostic = gap ?: choice.diagnostic,
                            )
                        }
                    }
                entries.ifEmpty {
                    listOf(candidate(target, diagnostic = gap ?: noSelection("a declared launch entry")))
                }
            }.distinct()

    private companion object {
        val packageStages = setOf("package", "sign")
    }
}
