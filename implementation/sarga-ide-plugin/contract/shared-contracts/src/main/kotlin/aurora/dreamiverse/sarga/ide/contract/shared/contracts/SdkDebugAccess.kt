package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Connects to an exact native context and forwards supported debugger actions. */
interface SdkDebugAccess {
    /** Checks whether the selected SDK route can be started and then attached to. */
    fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit>

    fun attach(request: DebugRequest, approval: DebugAttachApproval? = null): Operation<DebugSnapshot>
    fun observe(session: DebugSessionRef): Operation<DebugSnapshot>
    fun command(command: DebugCommand): Result<DebugSnapshot>
    fun detach(run: RunRef): Result<Unit>
}
