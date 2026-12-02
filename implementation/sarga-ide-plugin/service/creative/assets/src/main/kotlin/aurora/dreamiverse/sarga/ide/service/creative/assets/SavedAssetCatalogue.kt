package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.io.IOException
import java.io.OutputStream
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Browses explicitly selected saved files. Native asset semantics remain with the SDK. */
internal class SavedAssetCatalogue {
    fun search(query: AssetQuery): Result<Page<AssetView>> = read {
        val root = Path.of(query.target.workspace.root).toRealPath()
        val files = query.locations.flatMap { files(root, it) }.distinct().sorted().filter { path ->
            val kind = format(path)
            kind in formats && (query.kind == null || kind.equals(query.kind, ignoreCase = true)) &&
                (query.text?.let { root.relativize(path).toString().contains(it, ignoreCase = true) } != false)
        }
        val selection = query.copy(cursor = null).toString()
        val stamps = files.map(::stamp)
        val revision = "saved-files:" + hash((listOf(selection) + stamps).joinToString("\u0000").toByteArray(Charsets.UTF_8))
        val offset = offset(query.cursor, revision, files.size)
            ?: return@read assetFailure("asset.cursor", "Refresh the changed saved-file selection.")
        val entries = files.drop(offset).take(PAGE_SIZE).map { file ->
            val ref = ArtefactRef(file.toUri(), format(file), digest(file), query.target, null, null)
            view(file, ref)
        }
        if (stamps != files.map(::stamp)) return@read assetFailure("asset.changed", "Files changed during the asset search.")
        val next = (offset + entries.size).takeIf { it < files.size }?.let { "$revision/$it" }
        Result.success(Page(entries, next, revision))
    }

    fun inspect(ref: ArtefactRef, target: TargetRef): Result<AssetView> = read {
        val root = Path.of(target.workspace.root).toRealPath()
        val file = selected(root, ref.uri)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || format(file) !in formats ||
            !format(file).equals(ref.format, ignoreCase = true)) {
            return@read assetFailure("asset.format", "Select a supported saved asset file and its recorded format.")
        }
        val before = stamp(file)
        if (digest(file) != ref.identity) {
            return@read assetFailure("asset.changed", "The saved file differs from the selected asset revision.")
        }
        val view = view(file, ref)
        if (before == stamp(file)) Result.success(view)
        else assetFailure("asset.changed", "The saved file changed during inspection.")
    }

    private fun files(root: Path, location: Uri): List<Path> {
        val path = selected(root, location)
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) return listOf(path).filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
        return Files.walk(path).use { paths ->
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList()
        }
    }

    private fun selected(root: Path, location: Uri): Path {
        require(location.scheme == "file") { "Select a local asset file or folder." }
        val path = Path.of(location).toRealPath()
        require(path.startsWith(root)) { "Select a saved file or folder inside the workspace." }
        return path
    }

    private fun view(file: Path, ref: ArtefactRef): AssetView {
        val metadata = mapOf("origin" to "saved-file", "format" to ref.format, "bytes" to Files.size(file).toString())
        val previews = SavedAssetImages.read(file, ref)
        return AssetView(
            ref, emptyList(), emptyList(), emptyList(), previews.files,
            listOf(assetDiagnostic("asset.saved-file", "Native dependencies, usages and settings are unavailable for this saved file.", "info")) +
                previews.diagnostics,
            metadata + previews.metadata,
        )
    }

    private fun offset(cursor: String?, revision: String, size: Int): Int? =
        if (cursor == null) 0 else cursor.substringAfterLast('/').toIntOrNull()
            ?.takeIf { it in 1 until size && it % PAGE_SIZE == 0 && cursor.substringBeforeLast('/') == revision }

    private fun stamp(path: Path): String {
        val state = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return "$path|${state.size()}|${state.lastModifiedTime()}|${state.fileKey()}"
    }

    private fun format(path: Path): String = path.fileName.toString().substringAfterLast('.', "").lowercase()

    private fun digest(file: Path): String {
        val sha = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), sha).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(sha.digest())
    }

    private fun hash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun <T> read(action: () -> Result<T>): Result<T> = try {
        action()
    } catch (failure: IOException) {
        assetFailure("asset.read", failure.message ?: "The selected saved asset could not be read.")
    } catch (failure: UncheckedIOException) {
        assetFailure("asset.read", failure.message ?: "The selected asset folder could not be read.")
    } catch (failure: IllegalArgumentException) {
        assetFailure("asset.location", failure.message ?: "The selected saved asset location is invalid.")
    }

    private companion object {
        const val PAGE_SIZE = 25
        val formats = setOf(
            "blend", "glb", "gltf", "fbx", "obj", "stl", "usd", "usda", "usdc", "usdz", "uasset", "umap",
            "png", "jpg", "jpeg", "gif", "webp", "tif", "tiff", "exr", "wav", "flac", "mp3", "mp4", "webm", "mov",
        )
    }
}
