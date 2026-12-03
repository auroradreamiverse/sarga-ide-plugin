package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Binds debugger and inspection requests to the reviewed run in its owning SDK session. */
internal class SdkRunBinding(
    channel: SdkConnection,
    val run: RunRef,
    val world: String?,
) {
    val review: SdkRunReview = checkNotNull(run.sdkReview)
    val scope: SdkBuildScope
    val requests: SdkIdeRequests

    init {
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
            put("buildFingerprint", review.buildFingerprint)
            put("roleId", run.role)
            put("destinationId", run.destinationId)
            put("processRef", run.processId)
            world?.let { put("worldId", it) }
        }

    fun approval(): Map<String, String> =
        mapOf(
            "planId" to review.planId,
            "planRevision" to review.planRevision,
            "authorizationRef" to UUID.randomUUID().toString(),
        )

    private companion object {
        val SESSION_NAME = Regex("vinyasa-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    }
}
