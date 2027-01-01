package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes project import and target selection to clients. */
interface ProjectModelPort {
    /** Reviews the current declared producer and its exact authored inputs. */
    val buildItemReview: BuildItemReviewer get() = BuildItemReviewer.Unavailable

    /** Resolves the canonical authored source for the selected build item. */
    fun buildItemSource(query: BuildItemSourceQuery): Result<SourceSpan> =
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

    /** Reads the current published build-item hierarchy without invoking a build. */
    fun buildHierarchy(workspace: WorkspaceRef): Result<BuildHierarchy> = Result.success(BuildHierarchy(emptyList()))

    /** Opens the separately declared Presentation project, including workspaces without Sarga code. */
    fun openPresentation(root: Uri): Result<PresentationWorkspaceSnapshot> =
        Result.failure(listOf(Diagnostic("PRESENTATION_PROJECT_UNAVAILABLE", "error",
            "The workspace does not expose a Presentation project.", null, null, null)))

    /** Identifies a project and optionally loads its native target facts. */
    fun open(
        root: Uri,
        gradleInputsChanged: Boolean = false,
        discoverTargets: Boolean = true,
    ): Result<ProjectSnapshot>

    fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot>
    fun select(target: TargetRef): Result<TargetModel>
    fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>>
    fun current(workspace: WorkspaceRef): Result<ProjectSnapshot>
    fun close(workspace: WorkspaceRef): Unit
}
