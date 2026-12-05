package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads declared targets and capabilities and uses supported SDK workspace preparation operations. */
interface SdkProjectAccess {
    /** Provides the installed SDK's project planning and apply operations. */
    val nativeScaffolding: SdkScaffoldAccess

    /** Reads published targets for this workspace and dialect without preparing the Gradle model. */
    fun declaredTargets(
        workspace: WorkspaceRef,
        dialect: SourceDialect,
    ): Result<List<TargetModel>> =
        Result.failure(
            listOf(
                Diagnostic(
                    "sdk.project-declarations-unavailable",
                    "error",
                    "The active Sarga SDK provider does not expose declared project targets.",
                    null,
                    null,
                    null,
                ),
            ),
        )

    fun capabilities(target: TargetRef): Result<CapabilitySet>

    fun close(workspace: WorkspaceRef) = Unit

    fun prepareScaffold(request: ScaffoldRequest): Result<List<StarterFile>>
}
