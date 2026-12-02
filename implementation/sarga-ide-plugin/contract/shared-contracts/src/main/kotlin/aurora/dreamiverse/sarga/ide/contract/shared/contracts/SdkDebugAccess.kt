package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Connects to an exact native context and forwards supported debugger actions. */
interface SdkDebugAccess {
    fun attach(request: DebugRequest): Operation<DebugSnapshot>
    fun observe(session: DebugSessionRef): Operation<DebugSnapshot>
    fun command(command: DebugCommand): Result<DebugSnapshot>
    fun detach(run: RunRef): Result<Unit>
}
