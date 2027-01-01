package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionDraft
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.VerificationClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.service.project.model.ProjectToolVersionFiles
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** JSON-RPC extension on the same connection as the standard LSP methods. */
@Suppress("TooManyFunctions") // Exposes the typed workflow requests on one JSON-RPC endpoint.
@JsonSegment("sarga")
internal class SargaWorkflowRequests(
    private val clients: SargaClientComposition,
    private val workspaces: SargaWorkspaceService,
    private val operations: WorkflowOperations,
    private val actionContext: WorkspaceActionContext,
    private val sourceLineage: SourceLineageReader,
) {
    private val toolVersions = ProjectToolVersionFiles()
    private val projectViews = ProjectViewPages(workspaces, sourceLineage)
    private val presentationPages = PresentationProjectPages(workspaces, clients.presentation)
    private val pipelineDefinitions = PipelineDefinitionDispatch(clients, PipelineSourceScopes(workspaces))
    private val preparation = ActionPreparation(clients.project, workspaces, actionContext, sourceLineage)

    @JsonRequest("actions/context")
    fun actionContext(request: ActionContextSelection) = operations.read { actionContext.resolve(request) }

    @JsonRequest("project/open")
    fun openProject(request: OpenProject) = operations.read { workspaces.open(request.root) }

    @JsonRequest("project/openPresentation")
    fun openPresentationProject(request: OpenPresentation) =
        operations.read { workspaces.openPresentation(request.root, request.project) }

    @JsonRequest("project/current")
    fun currentProject(request: WorkspaceRef) = operations.read { workspaces.current(request) }

    @JsonRequest("project/refresh")
    fun refreshProject(request: WorkflowRequest<ActionGrant>) =
        operations.run(request.progressToken, workspace = request.input.workspace, accepted = { imported ->
            workspaces.accept(imported)
            imported.active?.let(workspaces::select)
        }) {
            workspace(
                request.input.workspace,
            ) { Result.success(clients.project.refresh(request.input.workspace, request.input)) }
        }

    @JsonRequest("project/prepareAction")
    fun prepareAction(
        request: WorkflowRequest<Confirmed<ActionPreparationSelection>>,
    ): CompletableFuture<WorkflowReply<PreparedActionContext>> {
        val selection = request.input.selection
        val target = selection.candidate.target
        return operations.run(request.progressToken, workspace = target?.workspace) {
            preparation.start(selection, request.input.grant)
        }
    }

    @JsonRequest("project/settings")
    fun projectSettings(workspace: WorkspaceRef) =
        operations.read {
            when (val project = workspaces.current(workspace)) {
                is Result.Failure -> {
                    project
                }

                is Result.Success -> {
                    val inventory =
                        if (project.value.targets.isEmpty()) {
                            Result.success(BuildHierarchy(emptyList()))
                        } else {
                            clients.project.buildHierarchy(workspace)
                        }
                    val settings = projectSettings(project.value, inventory)
                    Result.success(settings.copy(toolVersions = toolVersions.read(workspace)))
                }
            }
        }

    @JsonRequest("project/previewToolVersion")
    fun previewToolVersion(draft: ProjectToolVersionDraft) =
        operations.read {
            workspace(draft.workspace) {
                try {
                    Result.success(toolVersions.preview(draft))
                } catch (failure: IllegalArgumentException) {
                    workspaceFailure("project.tool-version", failure.message ?: "Invalid tool settings.")
                } catch (failure: IllegalStateException) {
                    workspaceFailure("project.tool-version", failure.message ?: "Cannot review tool settings.")
                } catch (failure: java.io.IOException) {
                    workspaceFailure("project.tool-version", failure.message ?: "Cannot read tool settings.")
                }
            }
        }

    @JsonRequest("project/buildHierarchy")
    fun buildHierarchy(workspace: WorkspaceRef) = operations.read { clients.project.buildHierarchy(workspace) }

    @JsonRequest("project/buildItemSource")
    fun buildItemSource(query: BuildItemSourceQuery) = operations.read { clients.project.buildItemSource(query) }

    @JsonRequest("project/measurements")
    fun measurements(query: BuildMeasurementQuery) = operations.read { clients.project.measurements(query) }

    @JsonRequest("project/select")
    fun selectTarget(request: TargetRef) = operations.read { workspaces.select(request) }

    @JsonRequest("project/types")
    fun projectTypes() = operations.read { clients.project.projectTypes }

    @JsonRequest("project/moduleChoices")
    fun moduleChoices(workspace: WorkspaceRef) =
        operations.read {
            clients.project.moduleChoices(workspace)
        }

    @JsonRequest("project/reviewModule")
    fun reviewModule(selection: ScaffoldModuleSelection) =
        operations.read {
            clients.project.reviewModule(selection)
        }

    @JsonRequest("project/createModule")
    fun createModule(approval: ScaffoldModuleApproval) = operations.read { clients.project.createModule(approval) }

    @JsonRequest("project/reviewNew")
    fun reviewNewProject(selection: ScaffoldProjectSelection) =
        operations.read { clients.project.reviewProject(selection) }

    @JsonRequest("project/createNew")
    fun createNewProject(approval: ScaffoldProjectApproval) =
        operations.read { clients.project.createProject(approval) }

    @JsonRequest("build/reviewItem")
    fun reviewBuildItem(request: BuildItemReviewQuery) =
        operations.read { target(request.target) { clients.project.buildItemReview.review(request) } }

    @JsonRequest("build/actions")
    fun buildActions(request: TargetRef) =
        operations.read { target(request) { clients.execution.buildCatalogue.actions(request) } }

    @JsonRequest("build/destinationActions")
    fun destinationBuildActions(request: DestinationBuildQuery) =
        operations.read {
            target(request.target) { clients.execution.buildCatalogue.actions(request.target, request.destinationId) }
        }

    @JsonRequest("build/validate")
    fun validate(request: BuildRequest) =
        operations.read { target(request.target) { reviewedBuild(request) { clients.execution.validate(request) } } }

    @JsonRequest("build/start")
    fun build(request: WorkflowRequest<BuildRequest>) =
        operations.run(request.progressToken, workspace = request.input.target.workspace) {
            target(request.input.target) {
                reviewedBuild(request.input) { Result.success(clients.execution.build(request.input)) }
            }
        }

    @JsonRequest("run/reviewItem")
    fun reviewRunItem(request: BuildItemReviewQuery) =
        operations.read {
            target(request.target) {
                if (request.runScope == null) {
                    workspaceFailure("run.item-selection", "Select an authored Run scope.")
                } else {
                    clients.project.buildItemReview.review(request)
                }
            }
        }

    @JsonRequest("run/authored")
    fun runAuthored(request: WorkflowRequest<AuthoredRunRequest>) =
        operations.run(request.progressToken, workspace = request.input.target.workspace) {
            val selection = request.input
            target(selection.target) {
                val review = selection.review
                when (val current = clients.project.buildItemReview.review(review.query)) {
                    is Result.Failure -> {
                        current
                    }

                    is Result.Success -> {
                        if (review.query.runScope == null || current.value != review) {
                            workspaceFailure("run.item-stale", "The authored selection changed. Review it again.")
                        } else {
                            Result.success(clients.execution.runAuthored(selection))
                        }
                    }
                }
            }
        }

    @JsonRequest("run/destinations")
    fun destinations(request: TargetRef) = operations.read { target(request) { clients.execution.destinations(request) } }

    @JsonRequest("run/destinationOptions")
    fun destinationOptions(query: RunDestinationQuery) =
        operations.read {
            when (val current = workspaces.requireTarget(query.target)) {
                is Result.Failure -> current
                is Result.Success -> clients.execution.runCatalogue.destinationOptions(query, current.value)
            }
        }

    @JsonRequest("run/buildAndRun")
    fun buildAndRun(request: WorkflowRequest<BuildRunRequest>) = launch(request, { it.build.target }, clients.execution::buildAndRun)

    @JsonRequest("run/existing")
    fun runExisting(request: WorkflowRequest<LaunchRequest>) = launch(request, { it.target }, clients.execution::runExisting)

    @JsonRequest("run/rerun")
    fun rerun(request: WorkflowRequest<Confirmed<RunRef>>) = launch(request, { it.selection.build.target }) {
        clients.execution.rerun(it.selection, it.grant)
    }

    @JsonRequest("run/stop")
    fun stop(request: RunRef) = operations.read { target(request.build.target) { clients.execution.stop(request) } }

    @JsonRequest("debug/launch")
    fun launchDebug(request: WorkflowRequest<DebugLaunchSelection>) = launch(request, { it.request.build.target }) {
        clients.execution.debugGame(it.request, it.role)
    }

    @JsonRequest("debug/launchSaved")
    fun launchSavedDebug(request: WorkflowRequest<DebugLaunchRequest>) =
        launch(request, { it.launch.target }, clients.execution::debugExisting)

    @JsonRequest("debug/attach")
    fun attachDebug(request: WorkflowRequest<DebugRequest>) = launch(request, { it.run.build.target }, clients.execution::attach)

    @JsonRequest("debug/observe")
    fun observeDebug(request: WorkflowRequest<DebugSessionRef>) =
        launch(request, { it.run.build.target }, clients.execution::observeDebug)

    @JsonRequest("debug/command")
    fun debugCommand(request: DebugCommand) = operations.read {
        target(request.run.build.target) { clients.execution.debug(request) }
    }

    @JsonRequest("debug/detach")
    fun detachDebug(request: RunRef) = operations.read {
        target(request.build.target) { clients.execution.detach(request) }
    }

    @JsonRequest("runtime/inspect")
    fun inspect(request: InspectionQuery) = operations.read {
        target(request.run.build.target) { clients.execution.inspect(request) }
    }

    @JsonRequest("runtime/capture")
    fun capture(request: WorkflowRequest<CaptureRequest>) = launch(request, { it.query.run.build.target }, clients.execution::capture)

    @JsonRequest("runtime/compare")
    fun compareCaptures(request: Comparison<RuntimeCapture>) = operations.read {
        target(request.before.run.build.target) { clients.execution.compareCaptures(request.before, request.after) }
    }

    @JsonRequest("runtime/openNative")
    fun openRuntimeTool(request: RuntimeToolSelection) = operations.read {
        target(request.run.build.target) { clients.execution.openNative(request.run, request.tool, request.grant) }
    }

    @JsonRequest("runtime/openSavedInsights")
    fun openSavedInsights(request: Confirmed<ArtefactRef>) =
        operations.read {
            target(request.selection.target) { clients.execution.openSavedInsights(request.selection, request.grant) }
        }

    @JsonRequest("artefacts/list")
    fun artefacts(request: ArtefactQuery) =
        operations.read {
            if (request.source != null || request.selection?.sourceSelector != null) {
                sourceLineage.receipts(request)
            } else {
                creative(request.target) { it.artefacts(request) }
            }
        }

    @JsonRequest("pipelines/sourceUses")
    fun sourcePipelines(query: SourcePipelineQuery) = operations.read { sourceLineage.pipelines(query) }

    @JsonRequest("artefacts/projectResults")
    fun projectResults(query: ProjectViewQuery) =
        operations.readCancellable { checkpoint ->
            projectViews.read(query, ProjectViewKind.RESULTS, checkpoint) { target, cursor ->
                val selected = ArtefactQuery(target, null, null, cursor, source = query.source)
                clients.useClients(target) { it.creative.artefacts(selected) }
            }
        }

    @JsonRequest("artefacts/open")
    fun openArtefact(request: ArtefactRef) = operations.read { creative(request.target) { it.open(request) } }

    @JsonRequest("artefacts/project")
    fun projectArtefact(request: ArtefactProjectionQuery) =
        operations.read { creative(request.ref.target) { it.project(request) } }

    @JsonRequest("pipelines/inspectSource")
    fun inspectPipelineSource(query: PipelineSourceQuery) =
        operations.readCancellable { pipelineDefinitions.inspect(query) }

    @JsonRequest("pipelines/validateSource")
    fun validatePipelineSource(query: PipelineSourceQuery) =
        operations.readCancellable { pipelineDefinitions.validate(query) }

    @JsonRequest("pipelines/previewConversion")
    fun previewPipelineConversion(selection: PipelineConversionSelection) =
        operations.readCancellable { pipelineDefinitions.previewConversion(selection) }

    @JsonRequest("pipelines/convertSource")
    fun convertPipelineSource(request: Confirmed<PipelineConversionReview>) =
        operations.readCancellable { pipelineDefinitions.convert(request.selection, request.grant) }

    @JsonRequest("pipelines/list")
    fun listPipelines(request: PipelineList) =
        operations.readCancellable { checkpoint ->
            creative(request.target) {
                val result = it.listPipelines(request.target, request.cursor)
                checkpoint()
                if (request.savedYamlOnly && result is Result.Success) {
                    val entries =
                        result.value.items.filter { entry ->
                            entry.runnable && entry.ref?.format?.lowercase() in setOf("yaml", "yml")
                        }
                    Result.success(result.value.copy(items = entries))
                } else {
                    result
                }
            }
        }

    @JsonRequest("pipelines/discover")
    fun pipelines(request: PipelineQuery) = operations.read { creative(request.target) { it.discoverPipelines(request) } }

    @JsonRequest("pipelines/graph")
    fun pipelineGraph(request: PipelineRequest) = operations.read { creative(request.target) { it.pipeline(request) } }

    @JsonRequest("pipelines/run")
    fun runPipeline(request: WorkflowRequest<PipelineRequest>) =
        operations.run(request.progressToken, workspace = request.input.target.workspace) {
            creative(request.input.target) { client ->
                when (val current = reviewedPipelineRun(request.input)) {
                    is Result.Failure -> current
                    is Result.Success -> Result.success(client.runPipeline(request.input))
                }
            }
        }

    @JsonRequest("pipelines/listRuns")
    fun listSharedPipelineRuns(target: TargetRef) = operations.read { creative(target) { it.listSharedRuns(target) } }

    @JsonRequest("pipelines/observeRun")
    fun observeSharedPipelineRun(request: WorkflowRequest<SharedRunSelection>) =
        operations.run(request.progressToken, workspace = request.input.target.workspace) {
            creative(request.input.target) { it.observeSharedRun(request.input) }
        }

    @JsonRequest("assets/search")
    fun assets(request: AssetQuery) = operations.read { creative(request.target) { it.assets(request) } }

    @JsonRequest("assets/inspect")
    fun asset(request: ArtefactRef) = operations.read { creative(request.target) { it.asset(request) } }

    @JsonRequest("assets/convert")
    fun convert(request: WorkflowRequest<AssetConversion>) =
        operations.run(request.progressToken, workspace = request.input.target.workspace) {
            creative(request.input.target) { Result.success(it.convert(request.input)) }
        }

    @JsonRequest("assets/compare")
    fun compareAssets(request: Comparison<AssetView>) = operations.read {
        creative(request.before.asset.target) { it.compareAssets(request.before, request.after) }
    }

    @JsonRequest("storyboards/list")
    fun storyboards(request: BoardList) = operations.read { creative(request.target) { it.boards(request.target, request.cursor) } }

    @JsonRequest("storyboards/project")
    fun projectStoryboards(query: ProjectViewQuery) =
        operations.readCancellable { checkpoint ->
            if (workspaces.presentationFor(query.workspace.root) != null) {
                presentationPages.read(query, checkpoint)
            } else {
                projectViews.read(query, ProjectViewKind.STORYBOARDS, checkpoint) { target, cursor ->
                    clients.useClients(target) { it.creative.boards(target, cursor) }
                }
            }
        }

    @JsonRequest("storyboards/board")
    fun presentationBoard(ref: PresentationBoardRef) =
        operations.read { presentation(ref.session.workspace) { clients.presentation.board(ref) } }

    @JsonRequest("storyboards/presentation")
    fun presentationView(request: PresentationBoardViewQuery) =
        operations.read { presentation(request.board.session.workspace) {
            clients.presentation.openView(request.board, request.entryId, request.playback)
        } }

    @JsonRequest("storyboards/timeline")
    fun presentationTimeline(query: PresentationTimelineQuery) =
        operations.read { presentation(query.selection.board.session.workspace) { clients.presentation.timeline(query) } }

    @JsonRequest("storyboards/playback")
    fun presentationPlayback(request: PresentationPlaybackWire) = operations.read {
        presentation(request.ref.board.session.workspace) {
            val command = request.command()
            if (command == null || request.expectedStateRevision?.isBlank() == true ||
                command != PresentationPlaybackCommand.Snapshot && request.expectedStateRevision == null) {
                workspaceFailure("storyboard.playback-selection", "Choose a playback command and the current state revision.")
            } else {
                clients.presentation.controlPlayback(PresentationPlaybackRequest(request.ref, command, request.expectedStateRevision))
            }
        }
    }

    @JsonRequest("storyboards/exportPlan")
    fun presentationExportPlan(selection: PresentationExportSelection) = operations.read {
        presentation(selection.timing.board.session.workspace) { clients.presentation.exportPlan(selection) }
    }

    @JsonRequest("storyboards/export")
    fun presentationExport(request: WorkflowRequest<PresentationExportReview>) =
        request.input.plan.selection.timing.board.session.workspace.let { selected ->
            operations.run(request.progressToken, workspace = selected) {
                presentation(selected) {
                    if (request.input.grant.workspace != selected) {
                        workspaceFailure("storyboard.export-scope", "Approve the export in its current workspace.")
                    } else {
                        Result.success(clients.presentation.export(request.input))
                    }
                }
            }
        }

    @JsonRequest("storyboards/receipt")
    fun storyboardReceipt(query: StoryboardReceiptQuery) = operations.read {
        presentation(query.workspace) {
            if (query.target == null) clients.presentation.openReceipt(query)
            else target(query.target) { clients.presentation.openReceipt(query.copy(target = it)) }
        }
    }

    @JsonRequest("storyboards/open")
    fun storyboard(request: ArtefactRef) = operations.read { creative(request.target) { it.board(request) } }

    @JsonRequest("storyboards/shot")
    fun shot(request: ShotSelection) = operations.read { creative(request.board.target) { it.shot(request.board, request.id) } }

    @JsonRequest("storyboards/shotAt")
    fun shotAt(request: BoardTime) = operations.read { creative(request.board.target) { it.shotAt(request.board, request.time) } }

    @JsonRequest("storyboards/shotPreview")
    fun shotPreview(request: ShotPreview) =
        operations.read {
            creative(request.board.target) { it.shotPreview(request.board, request.id, request.time, request.media) }
        }

    @JsonRequest("storyboards/actions")
    fun storyboardActions(request: StoryboardActionQuery) =
        operations.read {
            creative(request.board.target) { it.storyboardActions(request) }
        }

    @JsonRequest("storyboards/produce")
    fun produceBoard(request: WorkflowRequest<StoryboardProductionRequest>) =
        request.input.board.target.let { selected ->
            operations.run(request.progressToken, workspace = selected?.workspace) {
                creative(selected) { Result.success(it.produceBoard(request.input)) }
            }
        }

    @JsonRequest("storyboards/run")
    fun runBoard(request: WorkflowRequest<Confirmed<ArtefactRef>>) =
        request.input.selection.target.let { selected ->
            operations.run(request.progressToken, workspace = selected?.workspace) {
                creative(selected) { Result.success(it.runBoard(request.input.selection, request.input.grant)) }
            }
        }

    @JsonRequest("media/preview")
    fun preview(request: MediaRequest) = operations.read { creative(request.target) { it.preview(request) } }

    @JsonRequest("media/seek")
    fun seek(request: MediaTime) = operations.read { creative(request.view.source.target) { it.seek(request.view, request.time) } }

    @JsonRequest("media/compare")
    fun compareMedia(request: Comparison<MediaView>) = operations.read {
        creative(request.before.source.target) { it.compareMedia(request.before, request.after) }
    }

    @JsonRequest("media/render")
    fun render(request: WorkflowRequest<MediaRequest>) =
        operations.run(request.progressToken, workspace = request.input.target.workspace) {
            creative(request.input.target) { Result.success(it.render(request.input)) }
        }

    @JsonRequest("creative/openNative")
    fun openNative(request: Confirmed<ArtefactRef>) = operations.read {
        creative(request.selection.target) { it.openNative(request.selection, request.grant) }
    }

    @JsonRequest("tests/discover")
    fun tests(request: TargetRef) = operations.read { testing(request) { it.discover(request) } }

    @JsonRequest("tests/run")
    fun runTests(request: WorkflowRequest<TestRunRequest>) =
        request.input.cases.firstOrNull()?.target.let { selected ->
            operations.run(request.progressToken, workspace = selected?.workspace) {
                testing(selected) { Result.success(it.run(request.input)) }
            }
        }

    @JsonRequest("tests/rerun")
    fun rerunTest(request: WorkflowRequest<Confirmed<TestCaseResult>>) =
        operations.run(request.progressToken, workspace = request.input.selection.test.target.workspace) {
            testing(
                request.input.selection.test.target,
            ) { Result.success(it.rerun(request.input.selection, request.input.grant)) }
        }

    @JsonRequest("tests/compare")
    fun compareResults(request: ResultComparison) = operations.read {
        testing(request.before.target) { it.compare(request) }
    }

    @JsonRequest("operations/cancel")
    fun cancel(request: CancelOperation) = operations.read { operations.cancel(request.id) }

    private fun reviewedPipelineRun(request: PipelineRequest): Result<Unit> {
        val review = request.itemReview ?: return Result.success(Unit)
        val stage = review.placement
        val matchingOrigin =
            stage?.source?.let { it.uri == request.pipeline.uri && it.contentDigest == request.pipeline.identity } ==
                true
        val matchingStage =
            stage?.let { it.stage.id == request.stageId && it.pipeline.selector == request.registration?.id } == true
        return if (!matchingOrigin || !matchingStage || review.query.target != request.target) {
            workspaceFailure("run.item-selection", "Review the same pipeline stage and its inputs.")
        } else {
            when (val current = clients.project.buildItemReview.review(review.query)) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    when {
                        current.value != review -> {
                            workspaceFailure("run.item-stale", "The authored selection changed. Review it again.")
                        }

                        review.diagnostics.isNotEmpty() -> {
                            Result.failure(review.diagnostics)
                        }

                        else -> {
                            Result.success(Unit)
                        }
                    }
                }
            }
        }
    }

    private inline fun <T> reviewedBuild(
        request: BuildRequest,
        work: () -> Result<T>,
    ): Result<T> {
        val review = request.itemReview ?: return work()
        val current = clients.project.buildItemReview.review(review.query)
        return when {
            current is Result.Failure -> {
                current
            }

            review.query.target != request.target || review.query.runScope != null ||
                request.action != "compile" || request.declaredAction != null ||
                (current as? Result.Success)?.value != review -> {
                workspaceFailure(
                    "build.item-stale",
                    "The declared build item, source or input changed. Review it again.",
                )
            }

            review.diagnostics.isNotEmpty() -> {
                Result.failure(review.diagnostics)
            }

            else -> {
                work()
            }
        }
    }

    private fun <R, T> launch(
        request: WorkflowRequest<R>,
        select: (R) -> TargetRef?,
        start: (R) -> Operation<T>,
    ): CompletableFuture<WorkflowReply<T>> {
        val selected = select(request.input)
        return operations.run(request.progressToken, workspace = selected?.workspace) {
            target(selected) { Result.success(start(request.input)) }
        }
    }

    private inline fun <T> workspace(ref: WorkspaceRef, work: () -> Result<T>): Result<T> =
        when (val current = workspaces.current(ref)) {
            is Result.Failure -> current
            is Result.Success -> work()
        }

    private inline fun <T> target(ref: TargetRef?, work: (TargetRef) -> Result<T>): Result<T> {
        if (ref == null) return workspaceFailure("workspace.target", "Choose a project target for this selection.")
        return when (val current = workspaces.requireTarget(ref)) {
            is Result.Failure -> current
            is Result.Success -> work(current.value.ref)
        }
    }

    private inline fun <T> creative(
        ref: TargetRef?,
        crossinline work: (CreativeClientApi) -> Result<T>,
    ): Result<T> = target(ref) { selected -> clients.useClients(selected) { work(it.creative) } }

    private inline fun <T> presentation(ref: WorkspaceRef, work: () -> Result<T>): Result<T> =
        when (val current = workspaces.currentPresentation(ref)) {
            is Result.Failure -> current
            is Result.Success -> work()
        }

    private inline fun <T> testing(
        ref: TargetRef?,
        crossinline work: (VerificationClientApi) -> Result<T>,
    ): Result<T> = target(ref) { selected -> clients.useClients(selected) { work(it.verification) } }
}

internal data class OpenProject(val root: URI)

internal data class OpenPresentation(
    val root: URI,
    val project: URI? = null,
)

internal data class Confirmed<T>(val selection: T, val grant: ActionGrant)
internal data class Comparison<T>(val before: T, val after: T)
internal data class DebugLaunchSelection(val request: BuildRunRequest, val role: String)
internal data class RuntimeToolSelection(val run: RunRef, val tool: String, val grant: ActionGrant)

internal data class PipelineList(
    val target: TargetRef,
    val cursor: String? = null,
    val savedYamlOnly: Boolean = false,
)

internal data class BoardList(val target: TargetRef, val cursor: String? = null)
internal data class ShotSelection(val board: ArtefactRef, val id: String)
internal data class BoardTime(val board: ArtefactRef, val time: Duration)
internal data class ShotPreview(val board: ArtefactRef, val id: String, val time: Duration, val media: ArtefactRef? = null)
internal data class MediaTime(val view: MediaView, val time: Duration)

internal data class PresentationBoardViewQuery(
    val board: PresentationBoardRef,
    val entryId: String? = null,
    val playback: Boolean = false,
)

internal data class PresentationPlaybackWire(
    val ref: PresentationPlaybackRef,
    val kind: String,
    val expectedStateRevision: String? = null,
    val tick: Long? = null,
    val next: Boolean? = null,
    val range: StoryboardTickRange? = null,
) {
    fun command(): PresentationPlaybackCommand? = when (kind) {
        "snapshot" -> PresentationPlaybackCommand.Snapshot
        "play" -> PresentationPlaybackCommand.Play
        "pause" -> PresentationPlaybackCommand.Pause
        "close" -> PresentationPlaybackCommand.Close
        "clearLoop" -> PresentationPlaybackCommand.ClearLoop
        "seek" -> tick?.let(PresentationPlaybackCommand::Seek)
        "step" -> next?.let(PresentationPlaybackCommand::Step)
        "setLoop" -> range?.takeIf { it.start < it.endExclusive }?.let(PresentationPlaybackCommand::SetLoop)
        else -> null
    }
}
internal data class CancelOperation(val id: String)
