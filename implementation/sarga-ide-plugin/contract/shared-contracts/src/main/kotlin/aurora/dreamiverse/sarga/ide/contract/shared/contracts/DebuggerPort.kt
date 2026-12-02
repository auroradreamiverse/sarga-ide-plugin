package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Attaches to a compatible run and routes operations for that debugger session. */
interface DebuggerPort {
    fun attach(request: DebugRequest): Operation<DebugSnapshot>
    fun observe(session: DebugSessionRef): Operation<DebugSnapshot>
    fun command(command: DebugCommand): Result<DebugSnapshot>
    fun detach(run: RunRef): Result<Unit>
}
