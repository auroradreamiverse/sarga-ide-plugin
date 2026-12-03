package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes build, run, debugging and live inspection calls to both editors. */
interface ExecutionClientApi {
    /** Provides the available SDK build actions for an editor target. */
    val buildCatalogue: BuildActionAccess

    /** Discovers destinations for the selected target and optional build receipt. */
    val runCatalogue: RunDestinationAccess

    fun validate(request: BuildRequest): Result<List<Diagnostic>>
    fun build(request: BuildRequest): Operation<BuildOutput>
    fun destinations(target: TargetRef): Result<List<RunDestination>>
    fun buildAndRun(request: BuildRunRequest): Operation<RunSession>
    fun runExisting(request: LaunchRequest): Operation<RunSession>
    fun rerun(run: RunRef, grant: ActionGrant): Operation<RunSession>
    fun stop(run: RunRef): Result<Unit>
    fun debugGame(request: BuildRunRequest, role: String, approval: DebugAttachApproval? = null): Operation<DebugSnapshot>
    fun attach(request: DebugRequest, approval: DebugAttachApproval? = null): Operation<DebugSnapshot>
    fun observeDebug(session: DebugSessionRef): Operation<DebugSnapshot>
    fun debug(command: DebugCommand): Result<DebugSnapshot>
    fun detach(run: RunRef): Result<Unit>
    fun insightsPlan(ref: ArtefactRef): Result<RuntimeInsightsPlan>
    fun openInsights(plan: RuntimeInsightsPlan, grant: ActionGrant): Operation<RuntimeInsightsHandoff>
    fun inspect(query: InspectionQuery): Result<RuntimeObservation>
    fun capture(request: CaptureRequest): Operation<RuntimeCapture>
    fun compareCaptures(before: RuntimeCapture, after: RuntimeCapture): Result<ComparisonView>
    fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri>
}
