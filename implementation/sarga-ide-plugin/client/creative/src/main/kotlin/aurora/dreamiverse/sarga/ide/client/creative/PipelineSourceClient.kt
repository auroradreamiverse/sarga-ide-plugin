package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelinePort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

/** Provides the Creative client's saved-definition calls for a workspace or a target binding. */
class PipelineSourceClient(
    private val pipelines: PipelinePort,
) : PipelineSourceClientApi {
    override fun validatePipelineSource(source: PipelineSourceSelection): Result<List<Diagnostic>> =
        pipelines.validateSource(source)

    override fun convertPipelineSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef> = pipelines.convertSource(selection, grant)
}
