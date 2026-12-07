package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.client.authoring.AuthoringClient
import aurora.dreamiverse.sarga.ide.client.creative.CreativeClient
import aurora.dreamiverse.sarga.ide.client.creative.PipelineSourceClient
import aurora.dreamiverse.sarga.ide.client.creative.PresentationCreativeClient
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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.IdeClients
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleConnections
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import aurora.dreamiverse.sarga.ide.service.authoring.analysis.AnalysisService
import aurora.dreamiverse.sarga.ide.service.authoring.completion.CompletionService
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

/** Owns one editor connection and binds its typed clients to the selected target. */
class SargaClientComposition internal constructor(
    private val gradle: GradleAdapter,
    private val sdk: SargaSdkAdapter,
) : AutoCloseable {
    constructor() : this(SargaSdkAdapter())

    private constructor(sdk: SargaSdkAdapter) :
        this(GradleAdapter(GradleConnections(sdkHome = sdk.installedGradleHome())), sdk)

    internal val project = ProjectClient(ProjectModelService(gradle, sdk, sdk), ScaffoldingService(sdk, gradle))
    private val completion = CompletionService()
    internal val catalogues = completion.bundledCatalogues()
    internal val authoring = AuthoringClient(AnalysisService(sdk), completion)
    private val presentationArtefacts = ArtefactService(presentationReceipts = sdk.presentationStoryboards, sdkReceipts = sdk)
    private val standaloneBoards = checkNotNull(StoryboardService(provider = sdk.presentationStoryboards).presentation)
    internal val presentation = PresentationCreativeClient(
        standaloneBoards,
        MediaService(presentation = standaloneBoards, artefacts = presentationArtefacts),
        presentationArtefacts,
    )
    private val artefacts = object : ArtefactPort {
        override fun browse(query: ArtefactQuery) = bind(query.target) { ArtefactService(it.artefacts).browse(query) }

        override fun open(ref: ArtefactRef) =
            ref.target?.let { target -> bind(target) { ArtefactService(it.artefacts).open(ref) } }
                ?: Result.failure(listOf(Diagnostic("artefact.scope", "error", "Choose a target for this artefact.", null, null, null)))
    }

    internal val execution: ExecutionClient

    init {
        val build = BuildService(gradle, sdk)
        val run = RunService(sdk)
        val launch = GameLaunchFlow(artefacts, build, run)
        execution = ExecutionClient(build, run, launch, DebugAttachFlow(launch, DebuggerService(sdk)), RuntimeInspectionService(sdk))
    }

    /** Resolves all target-scoped providers through the same SDK connection. */
    fun bindClients(target: TargetRef): Result<IdeClients> =
        bind(target) { providers ->
            val boards = StoryboardService(providers.storyboards, sdk.presentationStoryboards)
            val artefacts = ArtefactService(providers.artefacts, sdk.presentationStoryboards, sdk)
            val media = MediaService(providers.media, boards.presentation, artefacts)
            val creative =
                CreativeClient(
                    artefacts,
                    PipelineService(providers.pipelines),
                    AssetService(providers.assets),
                    boards,
                    media,
                    ShotPreviewFlow(boards, media),
                )
            Result.success(
                IdeClients(
                    project,
                    authoring,
                    execution,
                    creative,
                    VerificationClient(TestingService(providers.testing, gradle)),
                    DeliveryClient(DistributionService(providers.delivery)),
                ),
            )
        }

    internal inline fun <T> useClients(
        target: TargetRef,
        work: (IdeClients) -> Result<T>,
    ): Result<T> =
        when (val binding = bindClients(target)) {
            is Result.Failure -> binding
            is Result.Success -> work(binding.value)
        }

    internal fun pipelineSourceActions(
        workspace: WorkspaceRef,
        sdkSelection: String,
    ): Result<Set<PipelineSourceAction>> =
        when (val provider = sdk.pipelineSources(workspace, sdkSelection)) {
            is Result.Failure -> provider
            is Result.Success -> Result.success(provider.value.sourceActions)
        }

    internal fun pipelineSourceClient(
        workspace: WorkspaceRef,
        sdkSelection: String,
    ): Result<PipelineSourceClientApi> =
        when (val provider = sdk.pipelineSources(workspace, sdkSelection)) {
            is Result.Failure -> provider
            is Result.Success -> Result.success(PipelineSourceClient(PipelineService(provider.value)))
        }

    internal fun sourceRunEntries(
        source: SourceSnapshot,
        range: Range?,
    ) = sdk.sourceRunEntries(source, range)

    internal fun nativeSourceEntry(
        source: SourceSnapshot,
        range: Range?,
    ) = sdk.nativeSourceEntry(source, range)

    internal fun sourcePipelineUses(
        source: SourceSnapshot,
        range: Range?,
        ownsSource: Boolean,
    ) = sdk.sourcePipelineUses(source, range, ownsSource)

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
