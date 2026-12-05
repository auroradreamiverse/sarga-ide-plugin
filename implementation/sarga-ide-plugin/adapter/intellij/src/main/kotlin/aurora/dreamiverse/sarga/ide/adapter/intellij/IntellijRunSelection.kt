package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal class IntellijRunSelection(
    private val requests: IntellijRequests,
) {
    suspend fun destination(
        target: TargetRef,
        id: String = "",
        build: ArtefactRef? = null,
        managedOnly: Boolean = false,
        entry: String? = null,
        role: String? = null,
    ): RunDestination? {
        val options =
            requests
                .read {
                    it.destinationOptions(
                        RunDestinationQuery(target, build, entry = entry, role = role),
                    )
                }.filter {
                    val native = it.launchFormats.isNotEmpty() && (build == null || it.id != "local-desktop")
                    !managedOnly || native
                }
        val selected =
            if (id.isNotBlank()) {
                checkNotNull(
                    options.firstOrNull { it.id == id },
                ) { "The configured Sarga run destination is unavailable." }
            } else {
                val ordered = if (build == null && !managedOnly) packagedDesktopFirst(options) else options
                requests.choose("Sarga Run Destination", ordered) { "${it.id} · ${it.platform} · ${it.architecture}" }
            }
        val errors = selected?.prerequisites.orEmpty().filter { it.severity == "error" }
        check(errors.isEmpty()) { errors.joinToString("\n") { it.message } }
        return selected
    }

    suspend fun buildForDebug(
        target: TargetRef,
        execute: suspend (BuildRequest) -> BuildOutput,
    ): BuildRunRequest? {
        val build = IntellijBuildChoices(requests).choose(target) { null } ?: return null
        val receipt =
            checkNotNull(execute(build).primary?.takeIf { it.launch != null }) {
                "The selected build did not publish a launchable Sarga receipt."
            }
        return launchInputs(receipt)?.let { inputs ->
            destination(target, build = receipt, managedOnly = true, entry = inputs.entry, role = inputs.role)?.let {
                launch(target, it, receipt, inputs = inputs)?.let { request -> BuildRunRequest(build, request) }
            }
        }
    }

    suspend fun buildAndLaunch(
        target: TargetRef,
        configured: ConfiguredRun? = null,
        managedOnly: Boolean = false,
    ): BuildRunRequest? {
        val role = configured?.role?.takeUnless(String::isBlank)
        val entry = configured?.entry?.takeUnless(String::isBlank)
        val destination =
            destination(
                target,
                configured?.destination.orEmpty(),
                managedOnly = managedOnly,
                entry = entry,
                role = role,
            )
                ?: return null
        return buildRequest(target, destination, configured?.action)?.let { build ->
            val inputs = launchInputs(null, role, build.declaredAction, entry) ?: return@let null
            launch(target, destination, action = build.declaredAction, inputs = inputs)?.let {
                BuildRunRequest(build, it)
            }
        }
    }

    suspend fun buildRequest(
        target: TargetRef,
        destination: RunDestination?,
        configuredAction: String? = null,
    ): BuildRequest? {
        if (destination != null && (destination.usesNativeBuild || destination.launchFormats.isNotEmpty())) {
            val selected = configuredAction?.takeUnless(String::isBlank)
            return IntellijBuildChoices(requests).choose(target, destination, selected) { null }
        }
        return legacyBuildRequest(target, destination, configuredAction)
    }

    private suspend fun legacyBuildRequest(
        target: TargetRef,
        destination: RunDestination?,
        configuredAction: String?,
    ): BuildRequest? {
        val action =
            configuredAction?.ifBlank { "compile" }
                ?: requests.text("Sarga Build Action", "SDK compile or a declared Gradle task path", "compile")
                ?: return null
        require(action == "compile" || action.startsWith(":")) { "Enter compile or a declared Gradle task path." }
        val platform = if (action == "compile") "jvm" else destination?.platform ?: "jvm"
        val architecture = if (action == "compile") "any" else destination?.architecture ?: "any"
        val grant =
            requests.review(
                target.workspace,
                action,
                target.graphFingerprint,
                "Build ${target.module} · ${target.target} with $action for $platform · $architecture?",
            )
        return grant?.let { BuildRequest(target, target.target, "client", platform, architecture, null, action, it) }
    }

    suspend fun launch(
        target: TargetRef,
        destination: RunDestination,
        ref: ArtefactRef? = null,
        action: BuildAction? = null,
        inputs: LaunchInputs? = null,
    ): LaunchRequest? {
        val choice = inputs ?: launchInputs(ref, action = action) ?: return null
        val selection =
            listOfNotNull(target.target, destination.id, choice.role, choice.entry, ref?.identity)
                .joinToString("\n")
        val grant =
            requests.review(
                target.workspace,
                "run",
                target.graphFingerprint,
                "Run this Sarga selection?\n$selection",
            )
        return grant?.let {
            LaunchRequest(
                target,
                ref,
                destination.id,
                ref?.launch?.variant ?: action?.variant ?: target.target,
                choice.entry,
                null,
                emptyList(),
                listOf(choice.role),
                false,
                it,
            )
        }
    }

    suspend fun launchInputs(
        ref: ArtefactRef?,
        selectedRole: String? = null,
        action: BuildAction? = null,
        selectedEntry: String? = null,
    ): LaunchInputs? =
        chooseLaunchInputs(
            ref?.launch?.roles ?: action?.roles,
            ref?.launch?.entries ?: action?.native?.entryIds,
            selectedRole,
            selectedEntry,
            action != null,
        )

    private suspend fun chooseLaunchInputs(
        roles: List<String>?,
        entries: List<String>?,
        configuredRole: String?,
        configuredEntry: String?,
        nativeBuild: Boolean,
    ): LaunchInputs? {
        val role =
            when {
                !configuredRole.isNullOrBlank() -> configuredRole
                roles != null -> roles.singleOrNull() ?: requests.choose("Runtime Role", roles) { it }
                else -> requests.text("Runtime Role", "Role to launch", "client")?.trim()?.takeIf(String::isNotEmpty)
            } ?: return null
        check(roles == null || role in roles) { "Choose a role offered by the SDK build." }
        return chooseLaunchEntry(entries, configuredEntry, nativeBuild)?.let { entry ->
            LaunchInputs(role, entry.trim().takeUnless(String::isBlank))
        }
    }

    private suspend fun chooseLaunchEntry(
        entries: List<String>?,
        configuredEntry: String?,
        nativeBuild: Boolean,
    ): String? {
        val entry =
            when {
                configuredEntry != null -> configuredEntry
                entries != null -> entries.singleOrNull() ?: requests.choose("Launch Entry", entries) { it }
                nativeBuild -> requests.text("Launch Entry", "Leave empty to use the archive's single entry", "")
                else -> ""
            }
        check(
            entry == null || entries == null || entry in entries,
        ) { "Choose an entry offered by the saved SDK build." }
        return entry
    }

    data class LaunchInputs(
        val role: String,
        val entry: String?,
    )
}

internal val RunDestination.usesNativeBuild: Boolean
    get() = id != "local" && id != "local-desktop"

internal fun packagedDesktopFirst(options: List<RunDestination>): List<RunDestination> {
    val packaged = options.firstOrNull { it.id == "desktop-packaged" } ?: return options
    return listOf(packaged) + options.filterNot { it === packaged }
}
