package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

internal class SdkDeclaredTargets(
    private val channel: SdkConnection,
) {
    fun read(dialect: SourceDialect): Result<List<TargetModel>> =
        try {
            discover(Path.of(channel.workspace.root).toRealPath(), dialect)
        } catch (failure: IOException) {
            sdkFailure("sdk.project-declarations", failure)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.project-declarations", failure)
        } catch (failure: IllegalStateException) {
            sdkFailure("sdk.project-declarations", failure)
        } catch (failure: InterruptedException) {
            sdkFailure("sdk.project-declarations", failure)
        } catch (failure: TimeoutException) {
            sdkFailure("sdk.project-declarations", failure)
        } catch (failure: ExecutionException) {
            sdkFailure("sdk.project-declarations", failure)
        }

    private fun discover(
        root: Path,
        dialect: SourceDialect,
    ): Result<List<TargetModel>> =
        when (val project = SdkPublishedProject.open(root)) {
            null -> {
                sdkFailure(
                    "PROJECT_DECLARATIONS_REQUIRED",
                    "Publish the Sarga project declaration to discover targets without Gradle preparation.",
                )
            }

            else -> {
                if ("ide" in
                    channel.commands
                ) {
                    discover(project, dialect)
                } else {
                    channel.unsupported("published project target facts")
                }
            }
        }

    private fun discover(
        project: SdkPublishedProject,
        dialect: SourceDialect,
    ): Result<List<TargetModel>> {
        val targets = mutableListOf<TargetModel>()
        val session = channel.ideAt(project.root)
        val capabilities = SdkTargetCapabilities(channel)
        for (target in project.targets) {
            val ref =
                TargetRef(
                    channel.workspace,
                    target.module,
                    target.name,
                    channel.handle,
                    project.graphRevision,
                    dialect,
                    target.directory.toUri(),
                )
            val requests = session.projectRequests(ref)
            val (_, scope) = requests.exportScope
            if (scope["graphRevision"] != project.graphRevision) break
            when (val snapshot = requests.capabilities(emptySet())) {
                is Result.Failure -> {
                    return snapshot
                }

                is Result.Success -> {
                    val facts =
                        requireNotNull(snapshot.value.projectFacts) {
                            "The Sarga SDK did not return published project facts for ${target.id}."
                        }
                    val identity = project.fingerprint(channel.handle, scope.getValue("sdkRevision"), target.id)
                    val available = capabilities.fromPublished(snapshot.value.capabilities)
                    targets +=
                        SdkDeclaredTargetFacts(project.root, target)
                            .model(ref.copy(graphFingerprint = identity), facts, available)
                }
            }
        }
        return if (targets.size == project.targets.size && project.isCurrent()) {
            Result.success(targets)
        } else {
            sdkFailure("sdk.project-stale", "Sarga project declarations changed during target discovery.")
        }
    }
}
