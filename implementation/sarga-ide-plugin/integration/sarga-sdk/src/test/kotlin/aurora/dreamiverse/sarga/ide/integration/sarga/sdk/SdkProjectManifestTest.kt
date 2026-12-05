package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkProjectManifestTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun retainsTheInstalledModelStarterFilesAndTargets() {
        val project = root.toRealPath()
        val manifest = SdkProjectManifest(project)
        val review = manifest.read(plan("model-project-plan.json"), "files")
        val selected = project.resolve("render-gallery")
        assertEquals(selected, manifest.destination(review, "render-gallery"))
        assertEquals(":", review.registrations.single().moduleId)
        assertEquals(listOf(":main", ":smoke"), review.registrations.single().targetIds)
        assertTrue(review.files.all { it.before == null && Path.of(it.path).startsWith(selected) })
        assertTrue(review.files.any { Path.of(it.path).endsWith("gradle/wrapper/gradle-wrapper.jar") })
        assertFalse(Files.exists(selected))
    }

    @Test
    fun retainsTheCourseGameRolesAndRejectsAnUnregisteredRole() {
        val response = plan("game-project-plan.json")
        val manifest = SdkProjectManifest(root.toRealPath())
        val review = manifest.read(response, "files")
        val native = review.registrations.flatMap { it.gameTargets }
        assertEquals(setOf("editor", "client", "dedicatedServer", "content"), native.map { it.target.role }.toSet())
        assertTrue(native.all { it.engine == "unreal" })
        val registration = response.items("registrations").first { it.has("gameTargets") } as ObjectNode
        registration.putArray("targetIds").add(":unrelated")
        val failure = assertThrows(IllegalArgumentException::class.java) { manifest.read(response, "files") }
        assertEquals("Sarga returned game facts for an unregistered target.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/outside/settings.gradle.kts",
            "../settings.gradle.kts",
            "render-gallery/../settings.gradle.kts",
            ".",
        ],
    )
    fun rejectsAnSdkFileThatDoesNotIdentifyAnOwnedProjectPath(locator: String) {
        val response = plan("model-project-plan.json")
        val first = response.items("files").first() as ObjectNode
        first.put("path", locator)
        assertThrows(
            IllegalArgumentException::class.java,
        ) { SdkProjectManifest(root.toRealPath()).read(response, "files") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "0", "false", "{}", "[]"])
    fun rejectsAMalformedBeforeDigestInsteadOfTreatingItAsANewFile(value: String) {
        val response = plan("model-project-plan.json")
        val first = response.items("files").first() as ObjectNode
        first.replace("before", sdkIdeJson.readTree(value))
        val failure =
            assertThrows(
                IllegalArgumentException::class.java,
            ) { SdkProjectManifest(root.toRealPath()).read(response, "files") }
        assertTrue(failure.message.orEmpty().contains("before"), failure.message)
    }

    @Test
    fun rejectsDuplicatePathsAndInvalidActionsOrDigests() {
        val manifest = SdkProjectManifest(root.toRealPath())
        val duplicate = plan("model-project-plan.json")
        duplicate.withArray("files").add(duplicate.items("files").first().deepCopy<ObjectNode>())
        val duplicated = assertThrows(IllegalArgumentException::class.java) { manifest.read(duplicate, "files") }
        assertEquals("The SDK project manifest is empty or contains duplicate paths.", duplicated.message)

        val update = plan("model-project-plan.json")
        (update.items("files").first() as ObjectNode).put("action", "update")
        val unpinned = assertThrows(IllegalArgumentException::class.java) { manifest.read(update, "files") }
        assertEquals("Sarga returned an inconsistent project file action.", unpinned.message)

        val digest = plan("model-project-plan.json")
        (digest.items("files").first() as ObjectNode).put("after", "unverified")
        val invalid = assertThrows(IllegalArgumentException::class.java) { manifest.read(digest, "files") }
        assertEquals("Sarga returned an invalid project file digest.", invalid.message)
    }

    @ParameterizedTest
    @CsvSource(
        "duplicate module,Sarga returned duplicate project module registrations.",
        "target in two modules,Sarga assigned the same project target to more than one module.",
        "duplicate target,Sarga returned invalid or duplicate project target identities.",
        "empty target,Sarga returned invalid or duplicate project target identities.",
        "duplicate game facts,Sarga returned duplicate game target facts.",
    )
    fun refusesManifestRegistrationsWithConflictingIdentities(
        scenario: String,
        message: String,
    ) {
        val response =
            plan(
                if (scenario ==
                    "duplicate game facts"
                ) {
                    "game-project-plan.json"
                } else {
                    "model-project-plan.json"
                },
            )
        val registrations = response.withArray("registrations")
        val module = registrations.first() as ObjectNode
        when (scenario) {
            "duplicate module" -> {
                registrations.add(module.deepCopy())
            }

            "target in two modules" -> {
                registrations
                    .addObject()
                    .put("moduleId", ":lighting")
                    .putArray("targetIds")
                    .add(":main")
            }

            "duplicate target" -> {
                module.withArray("targetIds").add(module.strings("targetIds").first())
            }

            "empty target" -> {
                module.withArray("targetIds").add("")
            }

            else -> {
                val game = registrations.first { it.has("gameTargets") } as ObjectNode
                val targets = game.withArray("gameTargets")
                targets.add(targets.first().deepCopy<ObjectNode>())
            }
        }
        val manifest = SdkProjectManifest(root.toRealPath())
        val invalid = assertThrows(IllegalArgumentException::class.java) { manifest.read(response, "files") }
        assertEquals(message, invalid.message)
        assertTrue(Files.notExists(root.resolve("render-gallery")))
    }

    @ParameterizedTest
    @CsvSource(
        "changed destination,The native plan did not identify the new Gradle project.",
        "unrelated creation,The native plan contains files outside its selected creation or registration paths.",
        "internal update,The native plan contains files outside its selected creation or registration paths.",
    )
    fun refusesAPlanThatClaimsAPathOutsideTheReviewedCreation(
        scenario: String,
        message: String,
    ) {
        val response = plan("model-project-plan.json")
        val file = response.items("files").first() as ObjectNode
        val name = if (scenario == "changed destination") "different-gallery" else "render-gallery"
        if (scenario == "unrelated creation") file.put("path", "settings.gradle.kts")
        if (scenario == "internal update") file.put("action", "update").put("before", sdkIdeText(file, "after"))
        val manifest = SdkProjectManifest(root.toRealPath())
        val review = manifest.read(response, "files")
        val invalid = assertThrows(IllegalArgumentException::class.java) { manifest.destination(review, name) }
        assertEquals(message, invalid.message)
        assertTrue(Files.notExists(root.resolve("settings.gradle.kts")))
    }

    @Test
    fun rejectsWrittenBytesThatDifferFromTheSdkReview() {
        val response = plan("model-project-plan.json")
        val project = root.toRealPath()
        val manifest = SdkProjectManifest(project)
        val review = manifest.read(response, "files")
        val file = Path.of(review.files.first().path)
        Files.createDirectories(file.parent)
        Files.writeString(file, "Locally edited before the result reached the IDE.")
        val invalid = assertThrows(IllegalArgumentException::class.java) { manifest.verifyWritten(review) }
        assertEquals("The applied SDK file does not match the reviewed bytes: $file", invalid.message)
        assertEquals("Locally edited before the result reached the IDE.", Files.readString(file))
    }

    @ParameterizedTest
    @CsvSource(
        "empty manifest,The SDK project manifest is empty or contains duplicate paths.",
        "root path,Sarga returned a project path outside the selected root.",
        "creation with past digest,Sarga returned an inconsistent project file action.",
    )
    fun rejectsAnSdkResultThatCannotDescribeTheReviewedNewProject(
        reason: String,
        message: String,
    ) {
        val response = plan("model-project-plan.json")
        val first = response.items("files").first() as ObjectNode
        when (reason) {
            "empty manifest" -> response.putArray("files")
            "root path" -> first.put("path", "..")
            else -> first.put("before", sdkIdeText(first, "after"))
        }

        val error =
            assertThrows(IllegalArgumentException::class.java) {
                SdkProjectManifest(root.toRealPath()).read(response, "files")
            }

        assertEquals(message, error.message)
    }

    private fun plan(name: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-batch/$name")).use { sdkIdeJson.readTree(it) as ObjectNode }
}
