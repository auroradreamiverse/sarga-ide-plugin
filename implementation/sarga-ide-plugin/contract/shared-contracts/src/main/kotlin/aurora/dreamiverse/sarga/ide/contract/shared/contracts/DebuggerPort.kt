package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Attaches to a compatible run and routes operations for that debugger session. */
interface DebuggerPort : DebugSessionAccess {
    /** Checks whether the selected SDK route can be started and then attached to. */
    fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit>

    /** Starts a configuration-stop debugger for an exact, approved launch. */
    fun launch(request: DebugLaunchRequest): Operation<DebugSnapshot>

    fun attach(request: DebugRequest): Operation<DebugSnapshot>

    fun observe(session: DebugSessionRef): Operation<DebugSnapshot>

    fun command(command: DebugCommand): Result<DebugSnapshot>

    /** Returns the current debugger binding for this exact run. */
    fun currentSession(run: RunRef): Result<DebugSessionRef>

    fun detach(run: RunRef): Result<Unit>
}
