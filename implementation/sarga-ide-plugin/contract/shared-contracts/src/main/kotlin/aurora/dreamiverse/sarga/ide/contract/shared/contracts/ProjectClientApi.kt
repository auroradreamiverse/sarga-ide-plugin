package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.security.MessageDigest
import java.util.HexFormat

/** Exposes the open, import, target selection and creation interactions. */
interface ProjectClientApi : ProjectScaffoldingClientApi {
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

    /** Prepares Gradle for one exact target after the initiating action receives approval. */
    fun prepare(
        target: TargetRef,
        grant: ActionGrant,
    ): Operation<PreparedProjectTarget>

    fun select(target: TargetRef): Result<TargetModel>
    fun current(workspace: WorkspaceRef): Result<ProjectSnapshot>
    fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>>

    fun close(workspace: WorkspaceRef): Unit

    companion object {
        /** Action ID for a trusted Gradle preparation grant. */
        const val PREPARE_ACTION = "gradle.import"

        /** Identifies the exact target and project revision presented for preparation approval. */
        fun preparationFingerprint(target: TargetRef): String {
            val fields =
                listOf(
                    target.workspace.id,
                    target.workspace.root.toASCIIString(),
                    target.workspace.revision.toString(),
                    target.module,
                    target.target,
                    target.sdk,
                    target.graphFingerprint,
                    target.dialect.id,
                    target.moduleRoot?.toASCIIString().orEmpty(),
                )
            val bytes = fields.joinToString("\u0000").toByteArray(Charsets.UTF_8)
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
    }
}

/**
 * Reports a successful Gradle preparation and the originating action's target resolution.
 *
 * @property project The new project revision to publish even if the selected target is unavailable.
 * @property target The same logical target on the new revision or the action's exact missing-target diagnostic.
 */
data class PreparedProjectTarget(
    val project: ProjectSnapshot,
    val target: Result<TargetModel>,
)
