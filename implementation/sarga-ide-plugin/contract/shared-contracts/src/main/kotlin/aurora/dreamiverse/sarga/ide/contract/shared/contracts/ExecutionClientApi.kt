package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes build, run, debugging and live inspection calls to both editors. */
@Suppress("TooManyFunctions") // The common execution facade groups the editor workflows.
interface ExecutionClientApi {
    /** Provides the available SDK build actions for an editor target. */
    val buildCatalogue: BuildActionAccess

    /** Discovers destinations for the selected target and optional build receipt. */
    val runCatalogue: RunDestinationAccess

    fun validate(request: BuildRequest): Result<List<Diagnostic>>
    fun build(request: BuildRequest): Operation<BuildOutput>

    fun destinations(target: TargetRef): Result<List<RunDestination>>

    fun buildAndRun(request: BuildRunRequest): Operation<RunSession>

    /** Runs the exact reviewed authored producer and selected cache mode. */
    fun runAuthored(request: AuthoredRunRequest): Operation<AuthoredRunOutcome>

    fun runExisting(request: LaunchRequest): Operation<RunSession>

    /** Starts a new run from the exact selected session and reviewed inputs. */
    fun rerun(
        run: RunRef,
        grant: ActionGrant,
    ): Operation<RunSession>

    /** Reads the exact local run and its reported phase. */
    fun runStatus(run: RunRef): Result<RunSession>

    /** Reads the recorded debugger binding for the selected run, when attached. */
    fun debugSession(run: RunRef): Result<DebugSessionRef>

    fun stop(run: RunRef): Result<Unit>
    fun debugGame(request: BuildRunRequest, role: String): Operation<DebugSnapshot>

    /** Starts a new debugger session from the verified saved build. */
    fun debugExisting(request: DebugLaunchRequest): Operation<DebugSnapshot>

    fun attach(request: DebugRequest): Operation<DebugSnapshot>
    fun observeDebug(session: DebugSessionRef): Operation<DebugSnapshot>
    fun debug(command: DebugCommand): Result<DebugSnapshot>
    fun detach(run: RunRef): Result<Unit>
    fun inspect(query: InspectionQuery): Result<RuntimeObservation>
    fun capture(request: CaptureRequest): Operation<RuntimeCapture>
    fun compareCaptures(before: RuntimeCapture, after: RuntimeCapture): Result<ComparisonView>
    fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri>
}
