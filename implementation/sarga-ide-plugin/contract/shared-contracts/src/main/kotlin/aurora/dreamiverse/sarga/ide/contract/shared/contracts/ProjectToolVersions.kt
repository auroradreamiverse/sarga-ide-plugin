package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.net.URI

/**
 * Portable version bounds and an optional project-scoped host path.
 *
 * @property toolId Sarga tool identifier.
 * @property minVersion Inclusive minimum version.
 * @property maxVersion Inclusive maximum version.
 * @property executablePath Optional absolute binary path.
 * @property installationPath Optional absolute installation root.
 */
data class ProjectToolVersion(
    val toolId: String,
    val minVersion: String,
    val maxVersion: String,
    val executablePath: String? = null,
    val installationPath: String? = null,
)

/**
 * Effective inputs from the selected project's documented declaration source.
 *
 * @property owner Authored, Gradle, missing, or invalid source state.
 * @property source Owning authored source, when available.
 * @property revision Saved authored declaration digest when editable.
 * @property tools Reported tool requirements in declaration order.
 * @property reason Read diagnostic when the source cannot be interpreted.
 */
data class ProjectToolVersions(
    val owner: String,
    val source: URI? = null,
    val revision: String? = null,
    val tools: List<ProjectToolVersion> = emptyList(),
    val reason: String? = null,
)

/**
 * Requested tool change scoped to one saved project declaration.
 *
 * @property workspace Exact selected workspace revision.
 * @property revision Digest of the saved declaration shown in Settings.
 * @property tool Requested version bounds and optional host path.
 */
data class ProjectToolVersionDraft(
    val workspace: WorkspaceRef,
    val revision: String,
    val tool: ProjectToolVersion,
)

/**
 * A single reviewed UTF-16 text replacement in the saved authored declaration.
 *
 * @property workspace Exact selected workspace revision.
 * @property source Owning authored run declaration.
 * @property revision Digest of the saved text before editing.
 * @property start Inclusive offset of the replacement.
 * @property end Exclusive offset of the replacement.
 * @property replacement Text to install at the reviewed range.
 * @property before Existing requirement when modifying a tool.
 * @property after Reviewed tool requirement.
 */
data class ProjectToolVersionEdit(
    val workspace: WorkspaceRef,
    val source: URI,
    val revision: String,
    val start: Int,
    val end: Int,
    val replacement: String,
    val before: ProjectToolVersion?,
    val after: ProjectToolVersion,
)
