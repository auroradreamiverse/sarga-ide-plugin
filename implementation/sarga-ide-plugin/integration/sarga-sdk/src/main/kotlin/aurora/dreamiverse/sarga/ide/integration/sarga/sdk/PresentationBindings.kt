package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationInstallationRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Selects and disposes the independently installed Presentation host for each workspace. */
internal class PresentationBindings(
    private val installation: PresentationInstallation = PresentationInstallation(),
    private val resolveRelease: (PresentationSelection) -> Result<PresentationRelease> = installation::discover,
) : AutoCloseable {
    private val active = mutableMapOf<WorkspaceRef, PresentationHost>()

    @Synchronized
    fun inspect(workspace: WorkspaceRef): Result<PresentationInstallationRef> = try {
        val pin = installation.selection(workspace).presentationValue()
        val cached = active[workspace]?.takeIf(PresentationHost::isAlive)?.ref
        val available = if (cached?.presentationRevision == pin.version && cached.manifestDigest == pin.manifestDigest) {
            true
        } else {
            when (val release = resolveRelease(pin)) {
                is Result.Success -> true
                is Result.Failure -> {
                    if (release.diagnostics.any { it.code != "PRESENTATION_PIN_NOT_INSTALLED" }) {
                        throw PresentationFailure(release.diagnostics)
                    }
                    false
                }
            }
        }
        Result.success(PresentationInstallationRef(pin.version, pin.manifestDigest, available))
    } catch (failure: PresentationFailure) {
        Result.failure(failure.diagnostics)
    } catch (failure: Exception) {
        sdkFailure("PRESENTATION_PIN_INVALID", failure)
    }

    @Synchronized
    fun open(workspace: WorkspaceRef): Result<PresentationHost> {
        return try {
            val selected = when (val pin = installation.selection(workspace)) {
                is Result.Failure -> {
                    release(workspace)
                    return pin
                }
                is Result.Success -> pin.value
            }
            active[workspace]?.let { host ->
                if (host.isAlive && host.ref.presentationRevision == selected.version &&
                    host.ref.manifestDigest == selected.manifestDigest) {
                    return Result.success(host)
                }
            }
            release(workspace)
            when (val installed = resolveRelease(selected)) {
                is Result.Failure -> installed
                is Result.Success -> {
                    val host = PresentationHost.start(workspace, installed.value)
                    val capabilities = host.query("capabilities.list", emptyMap())
                    when (capabilities) {
                        is Result.Failure -> {
                            host.close()
                            capabilities
                        }
                        is Result.Success -> {
                            if ("storyboardDocuments/1" !in capabilities.value.path("features").map { it.asText() }) {
                                host.close()
                                return sdkFailure("PRESENTATION_PIN_INVALID", "The installed host does not support storyboardDocuments/1.")
                            }
                            active[workspace] = host
                            Result.success(host)
                        }
                    }
                }
            }
        } catch (failure: Exception) {
            release(workspace)
            sdkFailure("PRESENTATION_PIN_INVALID", failure)
        }
    }

    @Synchronized
    fun bound(session: PresentationSessionRef): Result<PresentationHost> =
        when (val host = open(session.workspace)) {
            is Result.Failure -> host
            is Result.Success -> if (host.value.ref == session) {
                host
            } else {
                sdkFailure("OWNER_EXPIRED", "Refresh the board in the current Presentation host.")
            }
        }

    @Synchronized
    fun release(workspace: WorkspaceRef) {
        active.entries.removeIf { (previous, host) ->
            val sameWorkspace = previous.id == workspace.id && previous.root == workspace.root
            if (sameWorkspace) host.close()
            sameWorkspace
        }
    }

    @Synchronized
    override fun close() {
        active.values.forEach(PresentationHost::close)
        active.clear()
    }
}
