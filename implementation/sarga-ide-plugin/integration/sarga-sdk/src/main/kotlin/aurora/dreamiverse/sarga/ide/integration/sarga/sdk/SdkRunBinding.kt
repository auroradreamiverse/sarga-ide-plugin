package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Binds debugger and inspection requests to the reviewed run in its owning SDK session. */
internal class SdkRunBinding(
    channel: SdkConnection,
    val run: RunRef,
    world: String?,
) {
    private val native = run.nativeBinding
    val world: String? = native?.worldId ?: world
    val review: SdkRunReview = checkNotNull(run.sdkReview)
    val scope: SdkBuildScope
    val requests: SdkIdeRequests

    init {
        require(native == null || world == null || world == native.worldId) {
            "Select the world reported by Sarga for this run."
        }
        val target = checkNotNull(run.build.target)
        require(target.workspace == channel.workspace && SESSION_NAME.matches(review.hostSession)) {
            "Select a reviewed SDK run in the active workspace."
        }
        scope = SdkBuildScope.resolve(target)
        val declarations = scope.root.resolve("sarga.project.json")
        require(
            Files.isRegularFile(declarations, NOFOLLOW_LINKS) && artefactDigest(declarations) == review.graphRevision,
        ) {
            "The Sarga project declarations changed after launch."
        }
        requests =
            SdkIdeRequests(
                channel,
                review.hostSession,
                review.hostGeneration,
                mapOf(
                    "workspaceUri" to scope.root.toUri().toASCIIString(),
                    "sdkRevision" to review.sdkRevision,
                    "graphRevision" to review.graphRevision,
                    "moduleId" to scope.target.module,
                    "targetId" to scope.target.sdkTargetId(),
                    "dialect" to scope.target.dialect.id,
                ),
            )
    }

    fun binding(): Map<String, String> =
        buildMap {
            put("runId", checkNotNull(run.nativeRunId))
            put("buildFingerprint", native?.buildFingerprint ?: review.buildFingerprint)
            put("roleId", native?.roleId ?: run.role)
            put("destinationId", native?.destinationId ?: run.destinationId)
            put("processRef", run.processId)
            world?.let { put("worldId", it) }
        }

    fun observationReference(
        sequence: Long,
        profileId: String,
        revision: String,
    ): Map<String, Any> =
        mapOf(
            "ownerGeneration" to review.hostGeneration,
            "binding" to binding(),
            "sequence" to sequence,
            "profileId" to profileId,
            "revision" to revision,
        )

    fun approval(
        planId: String = review.planId,
        planRevision: String = review.planRevision,
    ): Map<String, String> =
        mapOf(
            "planId" to planId,
            "planRevision" to planRevision,
            "authorizationRef" to UUID.randomUUID().toString(),
        )

    val debuggerMode: String get() = if (world == null) "observe" else "interactive"

    fun reviewAttachment(binding: Map<String, String>): Result<Map<String, Any>> {
        val mode = debuggerMode
        val payload = mapOf("debugAttach" to mapOf("binding" to binding, "mode" to mode))
        return when (val plan = requests.query("run.plan", payload)) {
            is Result.Failure -> {
                if (plan.diagnostics.singleOrNull()?.code == "INVALID_REQUEST") {
                    Result.success(mapOf("binding" to binding, "review" to approval()))
                } else {
                    plan
                }
            }

            is Result.Success -> {
                val selection = plan.value
                require(
                    sdkIdeText(selection, "ownerGeneration") == review.hostGeneration &&
                        sdkIdeText(selection, "mode") == mode &&
                        selection.required("binding") == sdkIdeJson.valueToTree<JsonNode>(binding),
                ) { "Sarga reviewed a different run, process or debugger mode." }
                val prerequisites = sdkIdeDiagnostics(selection, "prerequisites")
                if (prerequisites.isEmpty()) {
                    val authorization =
                        approval(
                            sdkIdeText(selection, "planId"),
                            sdkIdeText(selection, "planRevision"),
                        )
                    Result.success(mapOf("binding" to binding, "review" to authorization, "mode" to mode))
                } else {
                    Result.failure(prerequisites)
                }
            }
        }
    }

    private companion object {
        private val SESSION_NAME = Regex("vinyasa-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    }
}
