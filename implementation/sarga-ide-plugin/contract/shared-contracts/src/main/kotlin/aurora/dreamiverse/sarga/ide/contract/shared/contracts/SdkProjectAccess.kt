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
    /** Reads the current exact producer and source revision for an item Build. */
    fun reviewBuildItem(
        project: ProjectSnapshot,
        query: BuildItemReviewQuery,
    ): Result<BuildItemReview> = BuildItemReviewer.Unavailable.review(query)

    /** Resolves the canonical authored source for the selected build item. */
    fun buildItemSource(
        project: ProjectSnapshot,
        query: BuildItemSourceQuery,
    ): Result<SourceSpan> =
        Result.failure(
            listOf(Diagnostic("project.item-source", "error", "Authored source is unavailable.", null, null, null)),
        )

    /** Reads the measurement set declared by the selected build item. */
    fun measurements(query: BuildMeasurementQuery): Result<BuildMeasurementSet> =
        Result.failure(
            listOf(
                Diagnostic("project.measurement-set", "error", "Measurement sets are unavailable.", null, null, null),
            ),
        )

    /** Projects the opened workspace's authored build-item declarations. */
    fun buildHierarchy(project: ProjectSnapshot): Result<BuildHierarchy> = Result.success(BuildHierarchy(emptyList()))

    fun presentationInstallation(workspace: WorkspaceRef): Result<PresentationInstallationRef?> = Result.success(null)

    /** Reads the published module structure before native target capabilities are available. */
    fun publishedModules(root: Uri): Map<String, Uri> = emptyMap()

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
}
