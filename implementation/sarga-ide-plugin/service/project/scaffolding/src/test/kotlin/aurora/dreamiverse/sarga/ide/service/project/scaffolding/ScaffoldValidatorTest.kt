package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ScaffoldValidatorTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun rejectsPlansThatNoLongerReferToADistinctDestinationInsideTheWorkspace() {
        val workspace = Files.createDirectory(root.resolve("workspace")).toRealPath()
        val existing = Files.createDirectory(workspace.resolve("existing"))
        val alias = Files.createSymbolicLink(workspace.resolve("alias"), existing)
        Files.writeString(workspace.resolve("settings.gradle.kts"), "rootProject.name = \"review\"")
        val destination = workspace.resolve("gallery")
        val change = write(destination.resolve("build.gradle.kts"))

        for (invalid in listOf(
            workspace,
            workspace.resolve("existing/../gallery"),
            root.resolve("other"),
            existing,
            alias.resolve("gallery"),
        )) {
            reject("destination is no longer available") {
                ScaffoldValidator.modulePaths(workspace, invalid, listOf(change))
            }
        }
        for (invalid in listOf(listOf(change, change), emptyList(), listOf(write(destination)))) {
            reject("duplicate paths or no destination files") {
                ScaffoldValidator.modulePaths(workspace, destination, invalid)
            }
        }
        ScaffoldValidator.modulePaths(workspace, destination, listOf(change))
    }

    @Test
    fun rejectsWritesOutsideTheModuleAndItsApprovedRegistrationPaths() {
        val workspace = root.toRealPath()
        val destination = workspace.resolve("gallery")
        val newFile = write(destination.resolve("build.gradle.kts"))
        val settings = Files.writeString(workspace.resolve("settings.gradle.kts"), "rootProject.name = \"review\"")
        val before = ScaffoldValidator.hash(settings)
        val review = write(settings).copy(before = before)
        val wrongPath = write(destination.resolve("src/../build.gradle.kts"))

        reject("Invalid scaffold path") { ScaffoldValidator.modulePaths(workspace, destination, listOf(wrongPath)) }
        for (outside in listOf(
            newFile.copy(before = before),
            write(settings),
            write(destination),
            write(workspace.resolve("README.md")),
        )) {
            reject("outside the reviewed module registration") {
                val changes = if (outside.path == newFile.path) listOf(outside) else listOf(newFile, outside)
                ScaffoldValidator.modulePaths(workspace, destination, changes)
            }
        }
        ScaffoldValidator.modulePaths(
            workspace,
            destination,
            listOf(newFile, review, write(workspace.resolve("sarga.project.json"))),
        )
    }

    private fun write(path: Path): FileChange =
        FileChange(path.toUri(), null, Bytes("plugins { base }\n".encodeToByteArray()))

    private fun reject(
        reason: String,
        perform: () -> Unit,
    ) {
        val failure = assertThrows(RuntimeException::class.java) { perform() }
        assertTrue(failure.message.orEmpty().contains(reason), failure.message)
    }
}
