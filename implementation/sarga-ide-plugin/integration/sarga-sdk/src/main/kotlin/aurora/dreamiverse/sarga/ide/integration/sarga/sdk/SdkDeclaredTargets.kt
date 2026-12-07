package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeclaredProjectTargets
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
    fun read(dialect: SourceDialect): Result<DeclaredProjectTargets> =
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
    ): Result<DeclaredProjectTargets> =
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
    ): Result<DeclaredProjectTargets> {
        val session = channel.ideAt(project.root)
        val workspace = session.workspaceRequests(dialect)
        val (_, scope) = workspace.exportScope
        if (scope["graphRevision"] != project.graphRevision) return stale()

        val sdkRevision = scope.getValue("sdkRevision")
        val fingerprint = project.fingerprint(channel.handle, sdkRevision)
        val discovered =
            if (project.targets.isEmpty()) {
                when (val admission = workspace.capabilities(setOf("editor.analyze"))) {
                    is Result.Failure -> admission
                    is Result.Success -> Result.success(emptyList())
                }
            } else {
                discoverTargets(project, dialect, session, sdkRevision)
            }
        return when (discovered) {
            is Result.Failure -> {
                discovered
            }

            is Result.Success -> {
                if (project.isCurrent()) {
                    val modules = project.modules.mapValues { it.value.toUri() }
                    Result.success(DeclaredProjectTargets(fingerprint, discovered.value, modules))
                } else {
                    stale()
                }
            }
        }
    }

    private fun discoverTargets(
        project: SdkPublishedProject,
        dialect: SourceDialect,
        session: SdkIdeSession,
        sdkRevision: String,
    ): Result<List<TargetModel>> {
        val targets = mutableListOf<TargetModel>()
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
            if (scope["graphRevision"] != project.graphRevision || scope["sdkRevision"] != sdkRevision) break
            when (val snapshot = requests.capabilities(emptySet())) {
                is Result.Failure -> {
                    return snapshot
                }

                is Result.Success -> {
                    val facts =
                        requireNotNull(snapshot.value.projectFacts) {
                            "The Sarga SDK did not return published project facts for ${target.id}."
                        }
                    val identity = project.fingerprint(channel.handle, sdkRevision, target.id)
                    val available = capabilities.fromPublished(snapshot.value.capabilities)
                    targets +=
                        SdkDeclaredTargetFacts(project.root, target)
                            .model(ref.copy(graphFingerprint = identity), facts, available)
                }
            }
        }
        return if (targets.size == project.targets.size) Result.success(targets) else stale()
    }

    private fun stale(): Result<Nothing> =
        sdkFailure("sdk.project-stale", "Sarga project declarations or the selected SDK changed during discovery.")
}
