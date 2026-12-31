package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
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
        val destination = workspace.resolve("gallery")
        val change = write(destination.resolve("build.gradle.kts"))

        val validator = ScaffoldValidator()
        for (invalid in listOf(
            workspace,
            workspace.resolve("existing/../gallery"),
            root.resolve("other"),
            existing,
            alias.resolve("gallery"),
        )) {
            reject("destination is no longer available") {
                validator.unchanged(plan(workspace, invalid, listOf(change)))
            }
        }
        for (invalid in listOf(listOf(change, change), emptyList(), listOf(write(destination)))) {
            reject("duplicate paths or no destination files") {
                validator.unchanged(plan(workspace, destination, invalid))
            }
        }
        val changedPlan = plan(workspace, destination, listOf(change)).copy(fingerprint = "another-preview")
        reject("preview has changed") { validator.unchanged(changedPlan) }
        validator.unchanged(plan(workspace, destination, listOf(change)))
    }

    @Test
    fun rejectsUnreviewedSettingsAndExistingFileOwnersInAPlan() {
        val workspace = root.toRealPath()
        val destination = workspace.resolve("gallery")
        val newFile = write(destination.resolve("build.gradle.kts"))
        val settings = Files.writeString(workspace.resolve("settings.gradle.kts"), "rootProject.name = \"review\"")
        val before = ScaffoldValidator.hash(settings)
        val review = write(settings).copy(before = before)

        val validator = ScaffoldValidator()
        val wrongPath = write(destination.resolve("src/../build.gradle.kts"))
        reject("Invalid scaffold path") { validator.unchanged(plan(workspace, destination, listOf(wrongPath))) }
        val existingOwner = newFile.copy(before = before)
        reject("Destination file already exists") {
            validator.unchanged(plan(workspace, destination, listOf(existingOwner)))
        }
        reject("existing file changed after preview") {
            validator.unchanged(plan(workspace, destination, listOf(newFile, review.copy(before = null))))
        }
        reject("existing file changed after preview") {
            validator.unchanged(plan(workspace, destination, listOf(newFile, write(destination))))
        }
        val approved = plan(workspace, destination, listOf(newFile, review))
        validator.unchanged(approved)
        Files.writeString(settings, "rootProject.name = \"revised\"")
        reject("existing file changed after preview") { validator.unchanged(approved) }
    }

    private fun write(path: Path): FileChange =
        FileChange(path.toUri(), null, Bytes("plugins { base }\n".encodeToByteArray()))

    private fun plan(
        workspace: Path,
        destination: Path,
        changes: List<FileChange>,
    ): ScaffoldPlan {
        val draft =
            ScaffoldPlan(WorkspaceRef("review", workspace.toUri(), 1), destination.toUri(), "", changes, emptyList())
        return draft.copy(fingerprint = ScaffoldValidator.fingerprint(draft))
    }

    private fun reject(
        reason: String,
        perform: () -> Unit,
    ) {
        val failure = assertThrows(RuntimeException::class.java) { perform() }
        assertTrue(failure.message.orEmpty().contains(reason), failure.message)
    }
}
