package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal class IntellijBuildChoices(
    private val requests: IntellijRequests,
) {
    suspend fun choose(
        target: TargetRef,
        destination: RunDestination? = null,
        actionId: String? = null,
        fallback: suspend () -> BuildRequest?,
    ): BuildRequest? {
        val destinationId = destination?.takeIf { it.usesNativeBuild }?.id
        val catalogue = catalogue(target, destination)
        val actions =
            catalogue.filter { action ->
                (actionId == null || actionId == action.id) &&
                    (
                        destination == null || destinationId != null ||
                            (action.id == "plan-archive" && "sarga-plan-archive" in destination.launchFormats)
                    )
            }
        check(destination == null || actions.isNotEmpty()) {
            "Choose an SDK build action supported by the selected run destination."
        }
        val choice =
            if (actions.isEmpty()) {
                Choice(null)
            } else {
                val options = actions.map(::Choice) + listOfNotNull(Choice(null).takeIf { destination == null })
                requests.choose("Sarga Build Action", options) { item ->
                    item.action?.let(::label)
                        ?: "SDK compile command or Gradle task"
                }
                    ?: return null
            }
        val action = choice.action
        return if (action == null) fallback() else review(target, action, destinationId)
    }

    suspend fun catalogue(target: TargetRef, destination: RunDestination?): List<BuildAction> =
        requests.read {
            val id = destination?.takeIf { it.usesNativeBuild }?.id
            if (id == null) it.buildActions(target) else it.destinationBuildActions(DestinationBuildQuery(target, id))
        }

    suspend fun review(
        target: TargetRef,
        action: BuildAction,
        destinationId: String?,
        role: String? = null,
    ): BuildRequest? {
        check(action.prerequisites.isEmpty()) { action.prerequisites.joinToString("\n") { it.message } }
        val selectedRole = role ?: action.roles.first()
        check(selectedRole in action.roles) { "The selected build role is no longer available." }
        val inputs = buildInputs(target, action) ?: return null
        val draft =
            BuildRequest(
                target,
                action.variant,
                selectedRole,
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                ActionGrant(target.workspace, action.id, false, "", ""),
                action,
                inputs,
                destinationId,
            )
        val detail =
            buildList {
                add("${target.module} · ${target.target}")
                add(label(action))
                destinationId?.let { add("Destination · $it") }
                add("Role · $selectedRole · ${action.toolchain}")
                add(cacheSummary(null))
                add("Cold is unavailable for SDK-managed builds.")
                add(action.stages.joinToString(" → "))
                add(action.inputRevision)
                action.native?.let { add("${it.engineBaseline} · ${it.toolchainRevision}") }
                inputs.forEach { (slot, receipt) -> add("$slot · ${receipt.receiptId} · ${receipt.identity}") }
            }.joinToString("\n")
        return requests
            .review(
                target.workspace,
                action.id,
                draft.approvalFingerprint,
                detail,
            )?.let { draft.copy(grant = it) }
    }

    private suspend fun buildInputs(
        target: TargetRef,
        action: BuildAction,
    ): Map<String, ArtefactRef>? {
        val slots = action.native?.inputIds.orEmpty()
        val receipts =
            if (slots.isEmpty()) {
                emptyList()
            } else {
                readSavedArtefacts(requests, target).filter { it.isAvailable() && it.ref.receiptId != null }.also {
                    check(it.isNotEmpty()) { "Run the producing stage to publish the required SDK input receipts." }
                }
            }
        val selections = linkedMapOf<String, ArtefactRef>()
        for (slot in slots) {
            val choice =
                requests.choose("Sarga Build Input · $slot", receipts) {
                    "${it.ref.receiptId} · ${it.ref.format} · ${it.ref.uri}"
                } ?: return null
            selections[slot] = choice.ref
        }
        return selections
    }

    fun label(action: BuildAction): String =
        "${action.id} · ${action.variant} · ${action.platform} · ${action.architecture} · ${action.profile}"

    private data class Choice(
        val action: BuildAction?,
    )
}
