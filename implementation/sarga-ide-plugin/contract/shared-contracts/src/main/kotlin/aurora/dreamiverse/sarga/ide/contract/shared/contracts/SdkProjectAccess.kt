package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The current published declaration fingerprint is available even when no targets are registered. */
data class DeclaredProjectTargets(
    /** Binds the declaration digests to the installed SDK identity. */
    val fingerprint: String,
    /** Target models admitted for the exact workspace and dialect. */
    val targets: List<TargetModel>,
    /** Canonical module directories, including modules without target registrations. */
    val modules: Map<String, Uri>,
)

/** Reads declared targets and capabilities and uses supported SDK workspace preparation operations. */
interface SdkProjectAccess {
    /** Provides the installed SDK's project planning and apply operations. */
    val nativeScaffolding: SdkScaffoldAccess

    fun presentationInstallation(workspace: WorkspaceRef): Result<PresentationInstallationRef?> = Result.success(null)

    /** Reads the current declarations for this workspace and dialect without preparing the Gradle model. */
    fun declaredTargets(
        workspace: WorkspaceRef,
        dialect: SourceDialect,
    ): Result<DeclaredProjectTargets> =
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
