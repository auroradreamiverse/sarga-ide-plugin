package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkScaffoldAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Retains reviewed plans with their original host, scope and exact displayed manifest. */
internal class SdkNativeScaffolds(
    private val sessions: SdkBindings,
) : SdkScaffoldAccess {
    private val catalogue = SdkStarterCatalogue()
    private val pending = linkedMapOf<String, Pending>()

    override fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>> =
        sdkProjectResult {
            when (val opened = connection(query)) {
                is Result.Failure -> {
                    opened
                }

                is Result.Success -> {
                    val channel = opened.value
                    if ("ide" in channel.commands) {
                        catalogue.list(channel.ide.workspaceRequests(query.dialect), query)
                    } else {
                        Result.success(emptyList())
                    }
                }
            }
        }

    override fun preview(request: ScaffoldRequest): Result<ScaffoldPlan> =
        sdkProjectResult {
            val query =
                ScaffoldStarterQuery(request.workspace, request.parent, request.kind, request.sdk, request.dialect)
            when (val opened = connection(query)) {
                is Result.Failure -> opened
                is Result.Success -> preview(opened.value, request, query)
            }
        }

    override fun apply(
        plan: ScaffoldPlan,
        grant: ActionGrant,
    ): Result<Uri> =
        sdkProjectResult {
            require(
                grant.trusted && grant.action == "project.create" && grant.workspace == plan.workspace &&
                    grant.selectionFingerprint == plan.fingerprint && grant.confirmation.isNotBlank(),
            ) { "Approve this exact native project plan before applying it." }
            val retained = consume(plan)
            val review =
                mapOf(
                    "planId" to retained.id,
                    "planRevision" to retained.revision,
                    "authorizationRef" to UUID.randomUUID().toString(),
                )
            when (val operation = retained.requests.start("project.apply", mapOf("review" to review))) {
                is Result.Failure -> operation
                is Result.Success -> applied(retained, operation.value.observe {})
            }
        }

    @Synchronized
    fun release(workspace: WorkspaceRef) {
        pending.values.removeIf { it.plan.workspace.id == workspace.id && it.plan.workspace.root == workspace.root }
    }

    @Synchronized
    fun clear() {
        pending.clear()
    }

    private fun connection(query: ScaffoldStarterQuery): Result<SdkConnection> {
        val root = Path.of(query.workspace.root).toRealPath()
        val parent = Path.of(query.parent).toRealPath()
        require(parent.startsWith(root) && Files.isDirectory(parent)) { "Select a parent inside the open workspace." }
        val scope = if (query.kind == "project") parent else root
        return sessions.open(query.workspace.copy(root = scope.toUri()), query.sdk)
    }

    private fun preview(
        channel: SdkConnection,
        request: ScaffoldRequest,
        query: ScaffoldStarterQuery,
    ): Result<ScaffoldPlan> {
        if ("ide" !in channel.commands) return channel.unsupported("reviewed project planning")
        val starter = checkNotNull(request.selectedStarter) { "Choose an offered SDK starter." }
        val parent = if (request.kind == "module") ":" else request.parentModule
        val game = request.gameSelection
        val selection =
            mapOf(
                "kind" to request.kind,
                "name" to request.name,
                "starterId" to starter.id,
                "starterRevision" to starter.revision,
                "dialect" to request.dialect.id,
                "toolchainId" to starter.toolchainId,
                "wrapperMode" to starter.wrapperMode,
            ) + listOfNotNull(parent?.let { "parentModuleId" to it }, game?.let { "gameSelection" to it })
        val requests = channel.ide.workspaceRequests(request.dialect)
        val available = catalogue.available(requests, query, starter, game)
        val approvedSelection = ScaffoldSelection(request.kind, request.dialect, starter, parent, game)
        return if (available is Result.Failure) {
            available
        } else {
            when (val response = requests.query("project.plan", mapOf("selection" to selection))) {
                is Result.Failure -> response
                is Result.Success -> reviewed(channel, requests, request, response.value, selection, approvedSelection)
            }
        }
    }

    private fun reviewed(
        channel: SdkConnection,
        requests: SdkIdeRequests,
        request: ScaffoldRequest,
        reply: JsonNode,
        selection: Map<String, Any>,
        approvedSelection: ScaffoldSelection,
    ): Result<ScaffoldPlan> {
        require(reply.required("selection") == sdkIdeJson.readTree(sdkIdeJson.writeValueAsBytes(selection))) {
            "The SDK returned a different starter selection."
        }
        val root = Path.of(channel.workspace.root).toRealPath()
        val manifest = SdkProjectManifest(root)
        val review = manifest.read(reply, "files").copy(selection = approvedSelection)
        val destination = manifest.destination(review, request.name)
        val id = sdkIdeText(reply, "planId")
        val revision = sdkIdeText(reply, "planRevision")
        val conflicts = sdkIdeDiagnostics(reply, "conflicts")
        val plan = ScaffoldPlan(request.workspace, destination.toUri(), "$id:$revision", emptyList(), conflicts, review)
        retain(Pending(id, revision, request.kind, root, requests, plan))
        return Result.success(plan)
    }

    private fun applied(
        retained: Pending,
        terminal: JsonNode,
    ): Result<Uri> {
        if (sdkIdeText(terminal, "status") != "ok") {
            val diagnostics = sdkIdeDiagnostics(terminal)
            require(diagnostics.isNotEmpty()) { "Sarga ended project creation without a diagnostic." }
            return Result.failure(diagnostics)
        }
        val result = terminal.required("result")
        val destination = Path.of(retained.plan.destination)
        val project = Path.of(java.net.URI(sdkIdeText(result, "projectUri")))
        val expected = if (retained.kind == "project") destination else retained.root
        val manifest = SdkProjectManifest(retained.root)
        val written = manifest.read(result, "writtenFiles")
        require(project == expected && written == retained.plan.review?.copy(selection = null)) {
            "The result does not match the approved project and file manifest."
        }
        manifest.verifyWritten(written)
        return Result.success(retained.plan.destination)
    }

    @Synchronized
    private fun retain(value: Pending) {
        pending[value.plan.fingerprint] = value
        if (pending.size > RETAINED_PREVIEWS) pending.remove(pending.keys.first())
    }

    @Synchronized
    private fun consume(plan: ScaffoldPlan): Pending {
        val retained = pending[plan.fingerprint]
        require(retained != null && retained.plan == plan && plan.diagnostics.isEmpty()) {
            "The native project preview changed, has conflicts, or expired. Preview it again."
        }
        pending.remove(plan.fingerprint)
        return retained
    }

    private data class Pending(
        val id: String,
        val revision: String,
        val kind: String,
        val root: Path,
        val requests: SdkIdeRequests,
        val plan: ScaffoldPlan,
    )

    private companion object {
        const val RETAINED_PREVIEWS = 64

        @Suppress("TooGenericExceptionCaught")
        inline fun <T> sdkProjectResult(run: () -> Result<T>): Result<T> =
            try {
                run()
            } catch (failure: Exception) {
                sdkFailure("sdk.project-review", failure)
            }
    }
}
