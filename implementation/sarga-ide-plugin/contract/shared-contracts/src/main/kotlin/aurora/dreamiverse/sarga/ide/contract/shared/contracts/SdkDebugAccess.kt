package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Connects to an exact native context and forwards supported debugger actions. */
interface SdkDebugAccess : DebugSessionAccess {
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

    fun detach(run: RunRef): Result<Unit>
}
