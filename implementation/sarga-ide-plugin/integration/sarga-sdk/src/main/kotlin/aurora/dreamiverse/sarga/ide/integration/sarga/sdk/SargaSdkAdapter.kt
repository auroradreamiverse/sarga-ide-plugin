package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

class SargaSdkAdapter(
    private val sessions: SdkBindings = SdkBindings(),
    private val reports: SdkResultMapper = SdkResultMapper(),
) : SdkProjectAccess, AutoCloseable {
    override fun capabilities(target: TargetRef): Result<CapabilitySet> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkProjectProvider(opened.value).capabilities(target)
        }

    override fun prepareScaffold(request: ScaffoldRequest): Result<ScaffoldPlan> =
        sdkFailure("sdk.unsupported", "The installed Sarga SDK has no public CLI operation for scaffold preview.")

    fun bind(target: TargetRef): Result<SdkProviders> {
        return when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> {
                val channel = opened.value
                val project = SdkProjectProvider(channel)
                val execution = SdkExecutionProvider(channel, reports)
                val creative = SdkCreativeProvider(channel)
                val results = SdkResultProvider(channel)
                Result.success(
                    SdkProviders(project, project, execution, execution, execution, execution,
                        creative, creative, creative, creative, creative, results, results),
                )
            }
        }
    }

    override fun close(workspace: WorkspaceRef) = sessions.release(workspace)

    override fun close() = sessions.close()
}

internal fun SdkConnection.unsupported(feature: String): Result<Nothing> =
    sdkFailure("sdk.unsupported", "Sarga SDK $revision does not expose a CLI operation for $feature.")

internal fun <T> SdkConnection.unsupportedOperation(feature: String): SdkOperation<T> =
    SdkOperation(feature) { unsupported(feature) }
