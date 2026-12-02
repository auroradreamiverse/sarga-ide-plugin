package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.client.authoring.AuthoringClient
import aurora.dreamiverse.sarga.ide.client.creative.CreativeClient
import aurora.dreamiverse.sarga.ide.client.creative.ShotPreviewFlow
import aurora.dreamiverse.sarga.ide.client.delivery.DeliveryClient
import aurora.dreamiverse.sarga.ide.client.execution.DebugAttachFlow
import aurora.dreamiverse.sarga.ide.client.execution.ExecutionClient
import aurora.dreamiverse.sarga.ide.client.execution.GameLaunchFlow
import aurora.dreamiverse.sarga.ide.client.project.ProjectClient
import aurora.dreamiverse.sarga.ide.client.verification.VerificationClient
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import aurora.dreamiverse.sarga.ide.service.authoring.analysis.AnalysisService
import aurora.dreamiverse.sarga.ide.service.authoring.completion.CompletionService
import aurora.dreamiverse.sarga.ide.service.authoring.documentation.DocumentationService
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.creative.assets.AssetService
import aurora.dreamiverse.sarga.ide.service.creative.media.MediaService
import aurora.dreamiverse.sarga.ide.service.creative.pipelines.PipelineService
import aurora.dreamiverse.sarga.ide.service.creative.storyboards.StoryboardService
import aurora.dreamiverse.sarga.ide.service.delivery.distribution.DistributionService
import aurora.dreamiverse.sarga.ide.service.execution.build.BuildService
import aurora.dreamiverse.sarga.ide.service.execution.debugger.DebuggerService
import aurora.dreamiverse.sarga.ide.service.execution.run.RunService
import aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection.RuntimeInspectionService
import aurora.dreamiverse.sarga.ide.service.project.model.ProjectModelService
import aurora.dreamiverse.sarga.ide.service.project.scaffolding.ScaffoldingService
import aurora.dreamiverse.sarga.ide.service.verification.testing.TestingService

/** Owns the editor connection's shared clients and the providers bound to selected targets. */
internal class SargaClientComposition(
    private val gradle: GradleAdapter = GradleAdapter(),
    private val sdk: SargaSdkAdapter = SargaSdkAdapter(),
) : AutoCloseable {
    val project = ProjectClient(ProjectModelService(gradle, sdk), ScaffoldingService(sdk, gradle))
    private val completion = CompletionService()
    val catalogues = completion.bundledCatalogues()
    val authoring = AuthoringClient(AnalysisService(sdk), completion, DocumentationService(sdk))
    private val artefacts = object : ArtefactPort {
        override fun browse(query: ArtefactQuery) = bind(query.target) { ArtefactService(it.artefacts).browse(query) }

        override fun open(ref: ArtefactRef) =
            ref.target?.let { target -> bind(target) { ArtefactService(it.artefacts).open(ref) } }
                ?: Result.failure(listOf(Diagnostic("artefact.scope", "error", "Choose a target for this artefact.", null, null, null)))
    }

    val execution: ExecutionClient

    init {
        val build = BuildService(gradle, sdk)
        val run = RunService(sdk)
        val launch = GameLaunchFlow(artefacts, build, run)
        execution = ExecutionClient(build, run, launch, DebugAttachFlow(launch, DebuggerService(sdk)), RuntimeInspectionService(sdk))
    }

    fun creative(target: TargetRef) = bind(target) {
        val boards = StoryboardService(it.storyboards)
        val media = MediaService(it.media)
        Result.success(CreativeClient(
            ArtefactService(it.artefacts), PipelineService(it.pipelines), AssetService(it.assets),
            boards, media, ShotPreviewFlow(boards, media),
        ))
    }

    fun verification(target: TargetRef) = bind(target) { Result.success(VerificationClient(TestingService(it.testing, gradle))) }

    fun delivery(target: TargetRef) = bind(target) { Result.success(DeliveryClient(DistributionService(it.delivery))) }

    override fun close() {
        try {
            sdk.close()
        } finally {
            gradle.close()
        }
    }

    private fun <T> bind(target: TargetRef, use: (SdkProviders) -> Result<T>): Result<T> =
        when (val providers = sdk.bind(target)) {
            is Result.Failure -> providers
            is Result.Success -> use(providers.value)
        }
}
