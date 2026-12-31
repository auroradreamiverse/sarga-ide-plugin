package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.TextEdit
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal data class FormatModulesRequest(
    val workspace: WorkspaceRef,
    val folders: List<URI>,
    val all: Boolean = false,
)

internal data class FormatModuleFile(
    val uri: URI,
    val version: Int?,
    val digest: String,
    val edits: List<TextEdit>,
)

internal data class FormatModulePreview(
    val workspace: WorkspaceRef,
    val files: List<FormatModuleFile>,
    val issues: List<String>,
)

internal class WorkspaceModuleFormatting(
    private val workspaces: SargaWorkspaceService,
    private val documents: LspDocuments,
    private val authoring: AuthoringClientApi,
) {
    fun preview(
        request: FormatModulesRequest,
        checkCancelled: () -> Unit,
    ): WorkflowReply<FormatModulePreview> {
        val scope = workspaces.current(request.workspace)
        if (scope is Result.Failure) return WorkflowReply(null, scope.diagnostics)
        val project = checkNotNull(scope.value())
        val roots = project.declaredModules.mapValues { canonical(it.value) }.filterValues { it != null }
        val selection =
            request.folders
                .map {
                    requireNotNull(canonical(it)) { "Select declared Sarga module folders." }
                }.toSet()
        require(selection.isNotEmpty()) { "Select declared Sarga module folders." }
        val modules =
            if (request.all) {
                val root = canonical(project.workspace.root)
                require(selection.singleOrNull() == root) { "Select the exact Sarga project root." }
                roots.keys
            } else {
                val matches = roots.filterValues(selection::contains)
                require(matches.values.toSet() == selection) { "Select only folders declared by this Sarga project." }
                matches.keys
            }
        val issues = mutableListOf<String>()
        val files =
            sources(project, modules, roots).mapNotNull { path ->
                checkCancelled()
                try {
                    review(project.workspace, path, issues)
                } catch (failure: IOException) {
                    issues += "$path · ${failure.message}"
                    null
                }
            }
        return WorkflowReply(FormatModulePreview(project.workspace, files, issues), emptyList())
    }

    private fun review(
        workspace: WorkspaceRef,
        path: Path,
        issues: MutableList<String>,
    ): FormatModuleFile? {
        val uri = path.toUri()
        val target = workspaces.targetFor(uri)?.ref
        if (target?.workspace != workspace || !workspaces.supports(target, "editor.edits.preview")) {
            issues += "$path · The owning target does not offer a formatter."
            return null
        }
        val open = documents.forSource(uri, null)
        val text = open?.text ?: Files.readString(path)
        val current = open ?: LspDocument(uri, 0, text, uri)
        val source = SourceSnapshot(target, uri, current.version.toLong(), text)
        val plan = query(source, open == null)
        if (plan is Result.Failure) {
            issues += plan.diagnostics.map { "$path · ${it.message}" }
        }
        val changes = plan.value()?.changes.orEmpty()
        return changes.takeIf { it.isNotEmpty() }?.let {
            val mapping = LspSourceMapping(documents)
            val edits = it.mapNotNull { change -> mapping.edit(change, current) }
            val unchanged = documents.forSource(uri, null) == open && workspaces.projectFor(uri)?.workspace == workspace
            if (edits.size != it.size || !unchanged) {
                issues += "$path · The source or owning project changed while formatting."
                null
            } else {
                FormatModuleFile(current.uri, open?.version, formatDigest(text), edits)
            }
        }
    }

    private fun query(
        source: SourceSnapshot,
        closeAfter: Boolean,
    ) = try {
        when (val installed = authoring.update(source)) {
            is Result.Failure -> installed
            is Result.Success -> authoring.edit(SourceQuery(source, "format", null, null, null, null))
        }
    } finally {
        if (closeAfter) authoring.close(source)
    }
}

private fun sources(
    project: ProjectSnapshot,
    modules: Set<String>,
    roots: Map<String, Path?>,
): List<Path> =
    project.targets
        .filter { it.ref.module in modules }
        .flatMap { target -> target.sources.mapNotNull(::canonical) }
        .distinct()
        .flatMap(::authoredFiles)
        .distinct()
        .filter { file ->
            val owner =
                roots.entries
                    .filter { it.value?.let(file::startsWith) == true }
                    .maxByOrNull { it.value?.nameCount ?: 0 }
            owner?.key in modules
        }.sorted()

private fun authoredFiles(root: Path): List<Path> {
    if (Files.isRegularFile(root)) return listOf(root).filter(::eligibleSource)
    return Files.walk(root).use { paths ->
        paths
            .filter { !Files.isSymbolicLink(it) && Files.isRegularFile(it) }
            .filter(::eligibleSource)
            .toList()
    }
}

private val nonSourceDirectories = setOf(".git", ".gradle", ".sarga", "build", "generated")

private fun eligibleSource(file: Path): Boolean =
    file.fileName.toString().endsWith(".sarga") && file.none { it.toString() in nonSourceDirectories }

private fun canonical(uri: URI): Path? =
    if (uri.scheme == "file" && uri.authority.isNullOrEmpty()) {
        runCatching { Path.of(uri).toRealPath() }.getOrNull()
    } else {
        null
    }

private fun formatDigest(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.replace("\r\n", "\n").toByteArray()))
