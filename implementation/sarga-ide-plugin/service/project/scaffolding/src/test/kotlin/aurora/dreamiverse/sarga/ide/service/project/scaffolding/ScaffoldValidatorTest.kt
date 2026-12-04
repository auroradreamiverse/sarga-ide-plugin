package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    fun rejectsDestinationsAcrossWorkspaceAndModuleBoundaries() {
        val workspace = Files.createDirectory(root.resolve("workspace")).toRealPath()
        val assets = Files.createDirectory(workspace.resolve("assets"))
        val outside = Files.createDirectory(root.resolve("other-gallery"))
        val file = Files.writeString(workspace.resolve("material.json"), "{}")
        val request = request(workspace)
        val module = request.copy(kind = "module")
        val nested = request.copy(kind = "submodule", parent = assets.toUri(), parentModule = ":assets")

        GradleAdapter().use { gradle ->
            val validator = ScaffoldValidator(gradle)
            val rejected =
                listOf(
                    request.copy(name = "../outside") to "directory name",
                    request.copy(parent = outside.toUri()) to "parent inside the workspace",
                    request.copy(parent = file.toUri()) to "parent inside the workspace",
                    request.copy(name = "assets") to "destination already exists",
                    request.copy(kind = "target") to "Unknown scaffold kind",
                    module.copy(parent = assets.toUri()) to "root project",
                    module.copy(parentModule = ":assets") to "root project",
                    nested.copy(parent = workspace.toUri()) to "parent of the submodule",
                    nested.copy(parentModule = null) to "parent of the submodule",
                    nested.copy(parentModule = ":invalid/path") to "parent of the submodule",
                )
            for ((choice, reason) in rejected) {
                reject(reason) { validator.request(choice) }
            }
            val settings = Files.writeString(workspace.resolve("settings.gradle.kts"), "include(\":assets\")")
            val layout = validator.request(nested)
            assertEquals(assets.resolve("gallery"), layout.destination)
            assertEquals(":assets:gallery", layout.module)
            assertEquals(settings, layout.settings)
        }
    }

    @Test
    fun enforcesStarterOptionsAndTheOwningGradleDialect() {
        val workspace = root.toRealPath()
        val request = request(workspace)
        val module = request.copy(kind = "module")

        GradleAdapter().use { gradle ->
            val validator = ScaffoldValidator(gradle)
            val rejected =
                listOf(
                    request.copy(starter = "mobile-game") to "empty starter",
                    request.copy(capabilities = setOf("unreal")) to "unreal",
                    request.copy(targets = listOf("smoke")) to "cannot generate targets",
                    request.copy(starter = "default", targets = listOf("main")) to "cannot generate targets",
                    request.copy(starter = "default", dialect = SourceDialect.JAVA) to "empty Java project",
                    request.copy(modules = listOf("assets/lighting")) to "unique Gradle path",
                    request.copy(modules = listOf("assets:lights", "assets:lights")) to "unique Gradle path",
                )
            for ((choice, reason) in rejected) {
                reject(reason) { validator.request(choice) }
            }
            val valid = request.copy(starter = "default", targets = listOf("main", "smoke"))
            assertTrue(validator.request(valid).sample)
            assertFalse(validator.request(request.copy(starter = "empty")).sample)

            val properties = Files.writeString(workspace.resolve("gradle.properties"), "sarga.dialect=java\n")
            reject("inherit the project's java dialect") { validator.request(module) }
            val javaModule = module.copy(dialect = SourceDialect.JAVA)
            reject("unambiguous Gradle settings") { validator.request(javaModule) }
            val settings = Files.writeString(workspace.resolve("settings.gradle"), "rootProject.name = 'review'")
            assertEquals(settings, validator.request(javaModule).settings)
            Files.writeString(workspace.resolve("settings.gradle.kts"), "rootProject.name = \"review\"")
            reject("unambiguous Gradle settings") { validator.request(javaModule) }
            Files.writeString(properties, "sarga.dialect=mixed\n")
            reject("sarga.dialect") { validator.request(javaModule) }
        }
    }

    @Test
    fun rejectsPlansThatNoLongerReferToADistinctDestinationInsideTheWorkspace() {
        val workspace = Files.createDirectory(root.resolve("workspace")).toRealPath()
        val existing = Files.createDirectory(workspace.resolve("existing"))
        val alias = Files.createSymbolicLink(workspace.resolve("alias"), existing)
        val destination = workspace.resolve("gallery")
        val change = write(destination.resolve("build.gradle.kts"))

        GradleAdapter().use { gradle ->
            val validator = ScaffoldValidator(gradle)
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
    }

    @Test
    fun rejectsUnreviewedSettingsAndExistingFileOwnersInAPlan() {
        val workspace = root.toRealPath()
        val destination = workspace.resolve("gallery")
        val newFile = write(destination.resolve("build.gradle.kts"))
        val settings = Files.writeString(workspace.resolve("settings.gradle.kts"), "rootProject.name = \"review\"")
        val before = ScaffoldValidator.hash(settings)
        val review = write(settings).copy(before = before)

        GradleAdapter().use { gradle ->
            val validator = ScaffoldValidator(gradle)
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

    private fun request(workspace: Path): ScaffoldRequest =
        ScaffoldRequest(
            WorkspaceRef("review", workspace.toUri(), 1L),
            workspace.toUri(),
            "gallery",
            "project",
            "sarga",
            SourceDialect.KOTLIN,
            null,
            emptyList(),
            emptySet(),
            emptyList(),
            wrapper = true,
        )

    private fun reject(
        reason: String,
        perform: () -> Unit,
    ) {
        val failure = assertThrows(RuntimeException::class.java) { perform() }
        assertTrue(failure.message.orEmpty().contains(reason), failure.message)
    }
}
