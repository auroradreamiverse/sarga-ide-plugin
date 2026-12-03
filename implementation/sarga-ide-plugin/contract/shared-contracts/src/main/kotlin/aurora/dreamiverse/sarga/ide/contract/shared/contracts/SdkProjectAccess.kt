package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads capabilities and uses supported SDK workspace preparation operations. */
interface SdkProjectAccess {
    /** Provides the installed SDK's project planning and apply operations. */
    val nativeScaffolding: SdkScaffoldAccess

    fun capabilities(target: TargetRef): Result<CapabilitySet>
    fun close(workspace: WorkspaceRef) = Unit
    fun prepareScaffold(request: ScaffoldRequest): Result<List<StarterFile>>
}
