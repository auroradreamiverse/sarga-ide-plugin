package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkBuildAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterFile
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

class SargaSdkAdapter(
    private val sessions: SdkBindings = SdkBindings(),
    private val reports: SdkResultMapper = SdkResultMapper(),
) : SdkProjectAccess, SdkLanguageAccess, SdkBuildAccess, SdkRunAccess, SdkDebugAccess, SdkInspectionAccess, AutoCloseable {
    override fun capabilities(target: TargetRef): Result<CapabilitySet> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkProjectProvider(opened.value).capabilities(target)
        }

    override fun prepareScaffold(request: ScaffoldRequest): Result<List<StarterFile>> =
        SdkProjectStarter.prepare(request.name) { scratch, arguments ->
            SdkConnection.query(sessions.executable(request.sdk), scratch, arguments)
        }

    override fun analyse(source: SourceSnapshot): Result<AnalysisResult> =
        language(source.target) { it.analyse(source) }

    override fun symbols(source: SourceSnapshot, offset: Int): Result<SemanticContext> =
        language(source.target) { it.symbols(source, offset) }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> =
        language(query.source.target) { it.navigate(query) }

    override fun edit(query: SourceQuery): Result<EditPlan> =
        language(query.source.target) { it.edit(query) }

    override fun docs(query: DocQuery): Result<Page<DocumentationEntry>> =
        language(query.target) { it.docs(query) }

    override fun browseDocs(request: DocumentationViewRequest): Operation<DocumentationView> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> SdkOperation("docs") { opened }
            is Result.Success -> opened.value.documentation.browse(request)
        }

    override fun closeDocs(view: DocumentationView): Result<Unit> =
        sessions.find(view.target)?.documentation?.close(view) ?: Result.success(Unit)

    private inline fun <T> language(target: TargetRef, run: (SdkLanguageAccess) -> Result<T>): Result<T> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> run(SdkProjectProvider(opened.value))
        }

    override fun check(request: BuildRequest): Result<List<Diagnostic>> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> opened
            is Result.Success -> SdkExecutionProvider(opened.value, reports).check(request)
        }

    override fun build(request: BuildRequest): Operation<BuildOutput> =
        when (val opened = sessions.open(request.target)) {
            is Result.Failure -> SdkOperation(request.action) { opened }
            is Result.Success -> SdkExecutionProvider(opened.value, reports).build(request)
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

    override fun stop(run: RunRef): Result<Unit> =
        run.build.target?.let(sessions::find)?.runs?.stop(run)
            ?: sdkFailure("sdk.run-unknown", "The exact Sarga run is unknown.")

    override fun resumeInputs(run: RunRef): Result<LaunchRequest> =
        run.build.target?.let(sessions::find)?.runs?.resumeInputs(run)
            ?: sdkFailure("sdk.run-unknown", "The exact Sarga run is unknown.")

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> =
        when (val opened = execution(request.run)) {
            is Result.Failure -> SdkOperation("debug.attach") { opened }
            is Result.Success -> opened.value.attach(request)
        }

    override fun command(command: DebugCommand): Result<DebugSnapshot> =
        when (val opened = execution(command.run)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.command(command)
        }

    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> =
        when (val opened = execution(session.run)) {
            is Result.Failure -> SdkOperation("debug.observe") { opened }
            is Result.Success -> opened.value.observe(session)
        }

    override fun detach(run: RunRef): Result<Unit> =
        when (val opened = execution(run)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.detach(run)
        }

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

    private fun execution(run: RunRef): Result<SdkExecutionProvider> {
        val target = run.build.target ?: return sdkFailure("sdk.run-unknown", "Choose a run with a bound Sarga target.")
        return when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> Result.success(SdkExecutionProvider(opened.value, reports))
        }
    }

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
                    SdkProviders(project, project, execution, channel.runs, execution, execution,
                        channel.artefacts, SdkPipelineProvider(channel, reports), creative, creative, creative, results, results),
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
