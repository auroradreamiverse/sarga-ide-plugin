package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel

/** Builds contextual selections from the exact SDK build and launch catalogues. */
internal class ExecutionActionChoices(
    private val workspaces: SargaWorkspaceService,
    private val clients: SargaClientComposition,
) {
    private val execution = clients.execution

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
    ): List<ContextualActionCandidate> {
        val current = workspaces.requireTarget(target.ref)
        return when {
            current is Result.Failure && project?.let(::gradleProject) == true -> {
                listOf(candidate(target, requiresPreparation = true))
            }

            current is Result.Failure -> {
                val issue = current.diagnostics.firstOrNull() ?: noSelection("a current project target")
                listOf(candidate(target, diagnostic = issue))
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
    }

    fun requiresPreparation(
        target: TargetModel,
        project: ProjectSnapshot?,
    ): Boolean =
        project?.let(::gradleProject) == true &&
            ("gradle" !in target.capabilities.available || workspaces.requireTarget(target.ref) is Result.Failure)

    fun sourceActions(
        targets: List<TargetModel>,
        builds: List<ContextualActionCandidate>,
        source: ResolvedActionSource,
    ): List<ContextualAction> {
        val choices = targets.flatMap { target -> sourceEntries(target, source) }
        val entries = choices.filter { it.second.planEntry }
        val operations = choices.filter { it.second.operationSource }
        return buildList {
            if (entries.isNotEmpty()) {
                add(
                    action(
                        "source.run-entry",
                        "Run This Entry",
                        choices(entries, builds, "run.plan", requiresBuild = false),
                    ),
                )
                add(action("source.build-run-entry", "Build and Run This Entry", choices(entries, builds, "run.plan")))
                add(action("source.debug-entry", "Debug This Entry", choices(entries, builds, "debug.launch")))
                add(
                    action(
                        "source.run-saved-build",
                        "Run Saved Build",
                        choices(entries, builds, "receipts.list", requiresBuild = false),
                    ),
                )
            }
            addAll(nativeSourceActions(targets, source))
            if (operations.isNotEmpty()) {
                add(
                    action(
                        "source.run-declared-operation",
                        "Run Declared Operation",
                        choices(operations, builds, "run.plan"),
                    ),
                )
            }
        }
    }

    private fun nativeSourceActions(
        targets: List<TargetModel>,
        source: ResolvedActionSource,
    ): List<ContextualAction> {
        val entries = targets.mapNotNull { target -> nativeSourceEntry(target, source) }
        if (entries.isEmpty()) return emptyList()
        return listOf(
            action(
                "game.run",
                "Run Game",
                entries.map { (target, choice) ->
                    choice.copy(diagnostic = capabilityDiagnostic(target, "run.plan") ?: choice.diagnostic)
                },
            ),
            action(
                "game.debug",
                "Debug Game",
                entries.map { (target, choice) ->
                    choice.copy(diagnostic = capabilityDiagnostic(target, "debug.launch") ?: choice.diagnostic)
                },
            ),
        )
    }

    private fun nativeSourceEntry(
        target: TargetModel,
        source: ResolvedActionSource,
    ): Pair<TargetModel, ContextualActionCandidate>? {
        if (target.gameTarget == null || capabilityDiagnostic(target, "build.actions.list") != null ||
            workspaces.requireTarget(target.ref) is Result.Failure
        ) {
            return null
        }
        val found = clients.nativeSourceEntry(source.snapshot(target.ref), source.selection)
        return (found as? Result.Success)?.value?.let { entry ->
            val choice =
                buildCandidate(target, entry.build).copy(
                    label = "${targetLabel(target)} · ${entry.entryId} · ${entry.role}",
                    entryId = entry.entryId,
                    role = entry.role,
                    nativeEntryLocation = entry.location?.let(source::pin),
                )
            target to choice
        }
    }

    private fun sourceEntries(
        target: TargetModel,
        source: ResolvedActionSource,
    ): List<Pair<TargetModel, SourceRunEntry>> {
        val unavailable = capabilityDiagnostic(target, "editor.navigate") != null
        if (unavailable || workspaces.requireTarget(target.ref) is Result.Failure) return emptyList()
        return when (val found = clients.sourceRunEntries(source.snapshot(target.ref), source.selection)) {
            is Result.Failure -> emptyList()
            is Result.Success -> found.value.map { target to it.copy(declaration = source.pin(it.declaration)) }
        }
    }

    private fun choices(
        entries: List<Pair<TargetModel, SourceRunEntry>>,
        builds: List<ContextualActionCandidate>,
        operation: String,
        requiresBuild: Boolean = true,
    ): List<ContextualActionCandidate> =
        entries.flatMap { (target, entry) ->
            val offered =
                builds.filter {
                    it.target == target.ref && (it.buildAction?.id == "plan-archive" || it.requiresGradlePreparation)
                }
            val candidates =
                when {
                    !requiresBuild -> listOf(candidate(target))
                    offered.isNotEmpty() -> offered
                    else -> listOf(candidate(target, diagnostic = noSelection("a plan archive build for this entry")))
                }
            candidates.map { choice ->
                val problem =
                    if (entry.launchable) {
                        capabilityDiagnostic(target, operation)
                    } else {
                        noSelection("an executable plan registered for this operation")
                    }
                choice.copy(
                    label = "${entry.className} · ${entry.selector}",
                    entryId = entry.selector,
                    sourceEntry = entry,
                    diagnostic = problem ?: choice.diagnostic,
                )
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
            val role = target.gameTarget?.target?.role
            val query = RunDestinationQuery(target.ref, role = role)
            when (val choices = execution.runCatalogue.destinationOptions(query, target)) {
                is Result.Failure -> {
                    listOf(candidate(target, diagnostic = choices.diagnostics.firstOrNull()))
                }

                is Result.Success -> {
                    choices.value
                        .map { destination ->
                            candidate(target, diagnostic = destination.prerequisites.firstOrNull()).copy(
                                label = destination.id,
                                role = role,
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

/** Keeps the standalone JVM launch choice out of native target menus and pickers. */
internal fun RunDestinationAccess.destinationOptions(
    query: RunDestinationQuery,
    target: TargetModel,
): Result<List<RunDestination>> {
    val options = destinationOptions(query)
    return if (options is Result.Success && target.gameTarget != null && !query.legacyOnly) {
        Result.success(options.value.filterNot { it.id == "local" })
    } else {
        options
    }
}
