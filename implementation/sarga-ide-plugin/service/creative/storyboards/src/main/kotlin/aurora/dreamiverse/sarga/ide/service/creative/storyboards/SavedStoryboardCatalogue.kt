package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Looks up explicitly registered file-backed boards within the current target. */
internal class SavedStoryboardCatalogue {
    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>> = read {
        val catalogue = load(target)
        val revision = catalogue.revision
        val offset = offset(cursor, revision, catalogue.sources.size)
            ?: return@read storyboardFailure("storyboard.cursor", "Refresh the changed storyboard catalogue.")
        val current = catalogue.sources.drop(offset).take(PAGE_SIZE).map(catalogue::open)
        val next = (offset + current.size).takeIf { it < catalogue.sources.size }?.let { "$revision/$it" }
        Result.success(Page(current, next, revision))
    }

    fun open(board: ArtefactRef, target: TargetRef): Result<StoryboardView> = read {
        val catalogue = load(target)
        val source = catalogue.sources.singleOrNull { it.ref == board }
            ?: return@read storyboardFailure("storyboard.revision", "The saved board is absent or has changed. Select its current revision.")
        Result.success(catalogue.open(source))
    }

    private fun load(target: TargetRef): Catalogue {
        val root = Path.of(target.workspace.root).toRealPath()
        val files = SavedStoryboardFiles(root)
        val declaration = root.resolve("sarga.project.json")
        if (Files.notExists(declaration, NOFOLLOW_LINKS)) return Catalogue(files, emptyMap(), emptyList(), "saved-boards:empty")

        val (project, projectPin) = files.read(files.inside(declaration), "JSON")
        require(project.path("schemaVersion").intValue() == 1) { "Unsupported saved project declaration version." }
        val id = "${target.module.trimEnd(':')}:${target.target}"
        val model = project.path("targets").singleOrNull { it.text("id") == id }
            ?: return Catalogue(files, emptyMap(), emptyList(), "saved-boards:$projectPin")
        val module = project.path("projects").singleOrNull { it.text("projectPath") == target.module }
        require(module != null) { "The selected storyboard target has no registered module directory." }
        val modulePath = files.resolve(root, module.path("directory").textValue() ?: "")
        val roots = model.path("resourceRoots").associate { it.field("id") to files.declaredPath(modulePath, it.field("path")) }
        val revisions = mutableListOf(id, projectPin)
        val boards = model.path("storyboardCatalogues").flatMap { item ->
            val binding = item.path("binding")
            val localRoot = item.path("projectResourceRoot")
            if (!localRoot.isObject || binding.text("role") != "CATALOGUE") return@flatMap emptyList()
            require(localRoot.field("id") == binding.field("rootId")) { "The saved storyboard catalogue root does not match its binding." }
            val directory = files.resolve(modulePath, localRoot.field("path"))
            val relative = listOfNotNull(binding.text("relativePrefix"), binding.field("relativePath")).joinToString("/")
            val (library, libraryPin) = files.read(files.resolve(directory, relative), item.field("format"))
            require(library.path("schemaVersion").intValue() == 1) { "Unsupported saved storyboard catalogue version." }
            revisions.add(libraryPin)
            library.path("documents").mapNotNull { document ->
                val source = document.path("selectedSource")
                val owner = source.path("owner")
                if (source.text("tag") != "file" || owner.text("tag") != "structuredDocument") return@mapNotNull null
                val format = source.field("format")
                val path = files.resolve(modulePath, owner.field("source"))
                val pin = files.fingerprint(path)
                val formatId = "storyboard-${format.lowercase()}"
                val ref = ArtefactRef(path.toUri(), formatId, pin, target, null, null)
                revisions.add("$path:$pin")
                BoardFile(document.field("id"), format, ref)
            }
        }.distinctBy { it.ref }.sortedWith(compareBy({ it.id }, { it.ref.uri.toString() }))
        val revision = files.hash(revisions.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        return Catalogue(files, roots, boards, "saved-boards:$revision")
    }

    private fun offset(cursor: String?, revision: String, size: Int): Int? =
        if (cursor == null) 0 else cursor.substringAfterLast('/').toIntOrNull()
            ?.takeIf { it in 1 until size && it % PAGE_SIZE == 0 && cursor.substringBeforeLast('/') == revision }

    private fun <T> read(action: () -> Result<T>): Result<T> = try {
        action()
    } catch (failure: IOException) {
        storyboardFailure("storyboard.read", failure.message ?: "The saved storyboard could not be read.")
    } catch (failure: IllegalArgumentException) {
        storyboardFailure("storyboard.declaration", failure.message ?: "The saved storyboard declaration is invalid.")
    } catch (failure: org.snakeyaml.engine.v2.exceptions.YamlEngineException) {
        storyboardFailure("storyboard.declaration", failure.message ?: "The saved storyboard YAML is invalid.")
    }

    private data class BoardFile(val id: String, val format: String, val ref: ArtefactRef)

    private class Catalogue(
        private val files: SavedStoryboardFiles,
        private val roots: Map<String, Path>,
        val sources: List<BoardFile>,
        val revision: String,
    ) {
        fun open(source: BoardFile): StoryboardView {
            val (document, digest) = files.read(files.inside(Path.of(source.ref.uri)), source.format)
            require(digest == source.ref.identity && document.field("id") == source.id) {
                "The saved storyboard source does not match its selected revision."
            }
            return SavedStoryboardView(files, roots).project(document, source.ref)
        }
    }

    private companion object {
        const val PAGE_SIZE = 25
    }
}
