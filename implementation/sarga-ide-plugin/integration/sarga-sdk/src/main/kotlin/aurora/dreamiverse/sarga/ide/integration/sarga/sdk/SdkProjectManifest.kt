package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldFileReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRegistration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldReview
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Decodes the SDK preview and checks the published files against those exact bytes. */
internal class SdkProjectManifest(
    private val root: Path,
) {
    fun read(
        response: JsonNode,
        filesField: String,
    ): ScaffoldReview {
        val files = response.items(filesField).map(::file)
        require(files.isNotEmpty() && files.distinctBy { it.path }.size == files.size) {
            "The SDK project manifest is empty or contains duplicate paths."
        }
        val registrations =
            response.items("registrations").map { registration ->
                val targets = registration.strings("targetIds")
                require(targets.none(String::isBlank) && targets.distinct().size == targets.size) {
                    "Sarga returned invalid or duplicate project target identities."
                }
                val gameTargets =
                    if (registration.has("gameTargets")) {
                        registration.items("gameTargets").map(::sdkPublishedGameTarget)
                    } else {
                        emptyList()
                    }
                val gameIds = gameTargets.map { it.target.targetId }
                require(gameIds.all { it in targets }) { "Sarga returned game facts for an unregistered target." }
                require(gameIds.distinct().size == gameIds.size) { "Sarga returned duplicate game target facts." }
                ScaffoldRegistration(sdkIdeText(registration, "moduleId"), targets, gameTargets)
            }
        require(registrations.distinctBy { it.moduleId }.size == registrations.size) {
            "Sarga returned duplicate project module registrations."
        }
        val targets = registrations.flatMap { it.targetIds }
        require(targets.distinct().size == targets.size) {
            "Sarga assigned the same project target to more than one module."
        }
        return ScaffoldReview(files, registrations)
    }

    fun destination(
        review: ScaffoldReview,
        name: String,
    ): Path {
        val directory =
            review.files
                .filter { it.before == null }
                .map { Path.of(it.path) }
                .filter { it.fileName.toString() == "build.gradle.kts" }
                .map { it.parent }
                .filter { it.fileName == Path.of(name) }
                .minByOrNull { it.nameCount }
        val destination = requireNotNull(directory) { "The native plan did not identify the new Gradle project." }
        require(
            destination != root && destination.fileName.toString() == name &&
                review.files.all { (it.before == null) == Path.of(it.path).startsWith(destination) },
        ) { "The native plan contains files outside its selected creation or registration paths." }
        return destination
    }

    fun verifyWritten(review: ScaffoldReview) {
        for (file in review.files) {
            val path = Path.of(file.path)
            require(
                Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path &&
                    artefactDigest(path) == file.after.digest,
            ) { "The applied SDK file does not match the reviewed bytes: $path" }
        }
    }

    private fun file(node: JsonNode): ScaffoldFileReview {
        val relative = Path.of(sdkIdeText(node, "path"))
        require(!relative.isAbsolute && relative == relative.normalize()) { "Sarga returned an invalid project path." }
        val path = root.resolve(relative).normalize()
        require(path != root && path.startsWith(root)) { "Sarga returned a project path outside the selected root." }
        val before = node.get("before")?.let { hash(sdkIdeText(node, "before")) }
        val action = sdkIdeText(node, "action")
        require((action == "create" && before == null) || (action == "update" && before != null)) {
            "Sarga returned an inconsistent project file action."
        }
        return ScaffoldFileReview(path.toUri(), before, hash(sdkIdeText(node, "after")))
    }

    private fun hash(value: String): FileHash {
        require(value.matches(sha256)) { "Sarga returned an invalid project file digest." }
        return FileHash("sha256", value)
    }

    private companion object {
        val sha256 = Regex("[0-9a-f]{64}")
    }
}
