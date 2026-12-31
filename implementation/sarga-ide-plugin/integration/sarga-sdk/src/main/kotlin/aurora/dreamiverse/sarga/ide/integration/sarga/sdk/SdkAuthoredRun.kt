package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.nio.file.Files
import java.nio.file.Path

internal class SdkAuthoredRun(
    private val channel: SdkConnection,
    private val reports: SdkResultMapper,
) {
    fun run(request: AuthoredRunRequest): Operation<AuthoredRunOutcome> =
        SdkOperation("run") {
            val command = prepare(request)
            if (command is Result.Failure) return@SdkOperation command
            val reply =
                execute(channel, (command as Result.Success).value, onErrorLine = { line ->
                    if (line.isNotBlank()) publish("run", OperationPhase.RUNNING, detail = line.take(4096))
                })
            val directory = channel.outputDirectory("build/sarga/ide")
            val path = Files.createTempFile(directory, "run-$id-", ".log")
            Files.writeString(path, listOf(reply.output, reply.errors).filter(String::isNotBlank).joinToString("\n"))
            val log = ArtefactRef(path.toUri(), "log", artefactDigest(path), request.target, id, null)
            publish("run", OperationPhase.RUNNING, outputs = listOf(log))
            if (reply.exitCode != 0) {
                reports.failure(reply, request.target, log)
            } else {
                val outputs = publicPipelineOutcome(reply, log).outputPaths
                Result.success(AuthoredRunOutcome(request.refreshScope, outputs, log))
            }
        }

    fun prepare(request: AuthoredRunRequest): Result<List<String>> {
        val review = request.review
        val scope = SdkBuildScope.resolve(request.target).root
        val refresh = request.refreshScope
        val option = runSelector(review.item.kind)
        return when {
            !approved(request) -> {
                sdkFailure("run.unapproved", "Approve the exact authored run and cache mode.")
            }

            option == null || !admitsPublicRun(review) -> {
                sdkFailure("run.authored-unavailable", "Use the reviewed SDK route for this selection.")
            }

            !admitsRefresh(request, scope) -> {
                sdkFailure("run.refresh-scope", "Review the cache scope of the selected project again.")
            }

            review.diagnostics.isNotEmpty() -> {
                Result.failure(review.diagnostics)
            }

            !current(review) -> {
                sdkFailure("run.item-stale", "The saved source or measurements changed. Review them again.")
            }

            else -> {
                Result.success(
                    listOf("-C", scope.toString()) + listOfNotNull("--refresh".takeIf { refresh != null }) +
                        listOf("run", option, review.item.selector),
                )
            }
        }
    }

    private fun approved(request: AuthoredRunRequest): Boolean {
        val grant = request.grant
        val exactAction = grant.action == "run.authored" && grant.selectionFingerprint == request.approvalFingerprint
        val exactWorkspace = grant.workspace == channel.workspace && request.target.workspace == channel.workspace
        val confirmed = grant.trusted && grant.confirmation.isNotBlank()
        return confirmed && exactAction && exactWorkspace
    }

    private fun admitsPublicRun(review: BuildItemReview): Boolean {
        val scope = review.query.runScope
        val wholeItem = scope != null && scope.stageId == null
        return review.publicRun && wholeItem && "run" in channel.commands
    }

    private fun admitsRefresh(
        request: AuthoredRunRequest,
        scope: Path,
    ): Boolean {
        val refresh = request.refreshScope ?: return true
        return channel.advertisesRefresh && refresh == request.review.refreshScope && refresh == scope.toUri()
    }

    private fun current(review: BuildItemReview): Boolean {
        val origin = Path.of(review.source.uri)
        val currentSource = Files.isRegularFile(origin) && artefactDigest(origin) == review.source.contentDigest
        return currentSource && review.measurements.all(::current)
    }

    private fun current(binding: BuildMeasurementBinding): Boolean {
        val path = Path.of(binding.variant)
        return Files.isRegularFile(path) && artefactDigest(path) == binding.digest.digest
    }

    private fun runSelector(kind: BuildHierarchyKind): String? =
        when (kind) {
            BuildHierarchyKind.COMPONENT -> "--component"
            BuildHierarchyKind.ASSEMBLY -> "--assembly"
            BuildHierarchyKind.PIPELINE -> "-pipeline"
            BuildHierarchyKind.OPERATION, BuildHierarchyKind.GAME_TARGET -> null
        }
}
