package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeclaredProjectTargets
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationInstallationRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkBuildAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardReceiptAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourcePipelineUse
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Path

/** Binds the installed SDK's project, authoring, build, execution and inspection providers. */
@Suppress("TooManyFunctions") // The facade routes independent ports to one scoped SDK session.
class SargaSdkAdapter(
    private val sessions: SdkBindings = SdkBindings(),
    private val reports: SdkResultMapper = SdkResultMapper(),
) : SdkProjectAccess,
    SdkLanguageAccess,
    SdkBuildAccess,
    SdkRunAccess,
    SdkDebugAccess by SdkDebugRoute(sessions),
    SdkInspectionAccess,
    SdkStoryboardReceiptAccess,
    AutoCloseable {
    private val presentationBindings = PresentationBindings()
    val presentationStoryboards: PresentationStoryboardAccess = RoutedPresentationStoryboards(presentationBindings)

    /** Reports the installed CLI's bundled Gradle repository to the editor composition. */
    fun installedGradleHome(): Path? = sessions.installedGradleHome()

    override fun presentationInstallation(workspace: WorkspaceRef): Result<PresentationInstallationRef> =
        presentationBindings.inspect(workspace)

    /** Reopens linked native output through the SDK's generic retained receipt API. */
    override fun openStoryboardSdkReceipt(target: TargetRef, ref: PresentationReceiptRef): Result<ArtefactRef> = presentationResult {
        require(ref.ownerKind == StoryboardReceiptOwner.SDK && ref.workspace == target.workspace.root)
        val saved = SdkSavedReceipts(sessions.open(target).presentationValue())
        val scope = checkNotNull(saved.scope(target)) { "Select the SDK target that produced the saved output." }
        saved.resolve(scope, ref.receiptId, ref.digest).presentationValue()
    }

    override fun buildHierarchy(project: ProjectSnapshot): Result<BuildHierarchy> = SdkBuildHierarchy().read(project)

    override fun reviewBuildItem(
        project: ProjectSnapshot,
        query: BuildItemReviewQuery,
    ): Result<BuildItemReview> =
        when (val opened = sessions.open(query.target)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val sdk = opened.value
                val run = query.runScope
                val publicRun = run != null && run.stageId == null && "run" in sdk.commands
                val canRefresh = sdk.advertisesRefresh && (publicRun || (run == null && "compile" in sdk.commands))
                val scope =
                    when {
                        !canRefresh -> null
                        publicRun -> SdkBuildScope.resolve(query.target).root.toUri()
                        else -> project.workspace.root
                    }
                SdkBuildItemReview(scope, publicRun) { buildItemSource(project, it) }.read(project, query)
            }
        }

    override fun buildItemSource(
        project: ProjectSnapshot,
        query: BuildItemSourceQuery,
    ): Result<SourceSpan> = SdkBuildItemSource(::sourceDeclaration, ::sourceTarget).read(project, query)

    private fun sourceDeclaration(
        source: SourceSnapshot,
        qualifiedName: String,
    ): Result<SourceSpan?> =
        when (val opened = sessions.open(source.target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkSourceRunEntries(opened.value).resolveType(source, qualifiedName)
        }

    private fun sourceTarget(
        project: ProjectSnapshot,
        targetId: String,
    ): Result<TargetModel> =
        when (val opened = sessions.openInstalled(project.workspace)) {
            is Result.Failure -> opened
            is Result.Success -> SdkDeclaredTargets(opened.value).sourceTarget(project.dialect, targetId)
        }

    override fun measurements(query: BuildMeasurementQuery): Result<BuildMeasurementSet> =
        SdkBuildMeasurements().read(query)

    override fun publishedModules(root: Uri): Map<String, Uri> =
        runCatching {
            val project = SdkPublishedProject.open(Path.of(root))
            project?.modules.orEmpty().mapValues { it.value.toUri() }
        }.getOrDefault(emptyMap())

    override fun declaredTargets(
        workspace: WorkspaceRef,
        dialect: SourceDialect,
    ): Result<DeclaredProjectTargets> =
        when (val opened = sessions.openInstalled(workspace)) {
            is Result.Failure -> opened
            is Result.Success -> SdkProjectProvider(opened.value).declaredTargets(workspace, dialect)
        }

    override fun capabilities(target: TargetRef): Result<CapabilitySet> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkProjectProvider(opened.value).capabilities(target)
        }

    /** Resolves published plan and operation classes against the selected SDK source. */
    fun sourceRunEntries(
        source: SourceSnapshot,
        range: Range?,
    ): Result<List<SourceRunEntry>> =
        when (val opened = sessions.open(source.target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkSourceRunEntries(opened.value).read(source, range)
        }

    /** Resolves a native build entry admitted by the SDK for the exact source snapshot. */
    fun nativeSourceEntry(
        source: SourceSnapshot,
        range: Range?,
    ): Result<SdkNativeSourceEntry?> =
        when (val opened = sessions.open(source.target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkNativeBuild(opened.value).sourceEntry(source, range)
        }

    /** Reads published definition and consumer links for one exact source. */
    fun sourcePipelineUses(
        source: SourceSnapshot,
        range: Range?,
        ownsSource: Boolean,
    ): Result<List<SourcePipelineUse>> =
        when (val opened = sessions.open(source.target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkSourcePipelineUses(opened.value).read(source, range, ownsSource)
        }

    override fun analyse(
        source: SourceSnapshot,
        editDocuments: List<SourceSnapshot>?,
    ): Result<AnalysisResult> = language(source.target) { it.analyse(source, editDocuments) }

    override fun symbols(
        source: SourceSnapshot,
        offset: Int,
        catalogueModules: Map<String, String>,
    ): Result<SemanticContext> = language(source.target) { it.symbols(source, offset, catalogueModules) }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> =
        language(query.source.target) { it.navigate(query) }

    override fun edit(query: SourceQuery): Result<EditPlan> =
        language(query.source.target) { it.edit(query) }

    private inline fun <T> language(target: TargetRef, run: (SdkLanguageAccess) -> Result<T>): Result<T> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> run(SdkProjectProvider(opened.value))
        }

    override fun actions(
        target: TargetRef,
        destinationId: String?,
    ): Result<List<BuildAction>> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkExecutionProvider(opened.value, reports).actions(target, destinationId)
        }

    override fun check(request: BuildRequest): Result<List<Diagnostic>> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkExecutionProvider(opened.value, reports).check(request)
        }

    override fun prepareGradlePublication(target: TargetRef): Result<Unit> {
        if (!SdkReceiptProducerSettings.enabled()) return Result.success(Unit)
        return when (val opened = sessions.open(target)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                runCatching {
                    SdkExecutionProvider(opened.value, reports).prepareGradlePublication(target)
                }.getOrElse { failure ->
                    sdkFailure("artefact.producer", failure.message ?: failure.javaClass.simpleName)
                }
            }
        }
    }

    override fun build(request: BuildRequest): Operation<BuildOutput> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> SdkOperation(request.action) { opened }
            is Result.Success -> SdkExecutionProvider(opened.value, reports).build(request)
        }

    override fun destinationOptions(query: RunDestinationQuery): Result<List<RunDestination>> =
        when (val opened = sessions.open(query.target)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.runs.destinationOptions(query)
        }

    override fun destinations(target: TargetRef): Result<List<RunDestination>> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.runs.destinations(target)
        }

    override fun resolve(request: LaunchRequest): Result<LaunchPlan> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.runs.resolve(request)
        }

    override fun launch(plan: LaunchPlan, grant: ActionGrant): Operation<RunSession> =
        when (val opened = sessions.open(plan.request.target)) {
            is Result.Failure -> SdkOperation("run") { opened }
            is Result.Success -> opened.value.runs.launch(plan, grant)
        }

    override fun runAuthored(request: AuthoredRunRequest): Operation<AuthoredRunOutcome> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> SdkOperation("run") { opened }
            is Result.Success -> SdkAuthoredRun(opened.value, reports).run(request)
        }

    override fun stop(run: RunRef): Result<Unit> =
        run.build.target?.let(sessions::find)?.runs?.stop(run)
            ?: sdkFailure("sdk.run-unknown", "The exact Sarga run is unknown.")

    override fun resumeInputs(run: RunRef): Result<LaunchRequest> =
        run.build.target?.let(sessions::find)?.runs?.resumeInputs(run)
            ?: sdkFailure("sdk.run-unknown", "The exact Sarga run is unknown.")

    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> =
        when (val opened = execution(query.run)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.inspect(query)
        }

    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> =
        when (val opened = execution(request.query.run)) {
            is Result.Failure -> SdkOperation("capture") { opened }
            is Result.Success -> opened.value.capture(request)
        }

    override fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri> =
        when (val opened = execution(run)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.openNative(run, tool, grant)
        }

    override fun openSavedInsights(
        ref: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> {
        val target =
            ref.target ?: return sdkFailure("sdk.runtime-receipt", "Choose a capture receipt with a Sarga target.")
        return when (val selected = sessions.open(target)) {
            is Result.Failure -> selected
            is Result.Success -> SdkNativeInspection(selected.value).openSavedInsights(ref, grant)
        }
    }

    private fun execution(run: RunRef): Result<SdkExecutionProvider> {
        val target = run.build.target ?: return sdkFailure("sdk.run-unknown", "Choose a run with a bound Sarga target.")
        return when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> Result.success(SdkExecutionProvider(opened.value, reports))
        }
    }

    /** Opens the SDK pipeline source operations before a registered target is available. */
    fun pipelineSources(
        workspace: WorkspaceRef,
        sdk: String = "sarga",
    ): Result<SdkPipelineAccess> =
        when (val opened = sessions.open(workspace, sdk)) {
            is Result.Failure -> opened
            is Result.Success -> Result.success(SdkPipelineSourceOperations(opened.value, reports))
        }

    /** Binds provider ports to the SDK selected for the target. */
    fun bind(target: TargetRef): Result<SdkProviders> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val channel = opened.value
                val project = SdkProjectProvider(channel)
                val execution = SdkExecutionProvider(channel, reports)
                val creative = SdkCreativeProvider(channel)
                val results = SdkResultProvider(channel)
                Result.success(
                    SdkProviders(
                        project = project,
                        language = project,
                        build = execution,
                        run = channel.runs,
                        debug = execution,
                        inspection = execution,
                        artefacts = channel.artefacts,
                        pipelines = SdkPipelineSourceOperations(channel, reports),
                        assets = creative,
                        storyboards = creative,
                        media = creative,
                        testing = results,
                        delivery = results,
                    ),
                )
            }
        }

    override fun close(workspace: WorkspaceRef) {
        presentationBindings.release(workspace)
        sessions.release(workspace)
    }

    override fun close() {
        presentationBindings.close()
        sessions.close()
    }
}

internal fun SdkConnection.unsupported(feature: String): Result<Nothing> =
    sdkFailure("sdk.unsupported", "Sarga SDK $revision does not expose a CLI operation for $feature.")

internal fun <T> SdkConnection.unsupportedOperation(feature: String): SdkOperation<T> =
    SdkOperation(feature) { unsupported(feature) }
